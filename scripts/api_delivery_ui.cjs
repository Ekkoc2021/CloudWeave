// Run after api_delivery_check.py on the disposable service only.
'use strict';
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const base=(process.env.CW_SOAK === 'isolated' && process.env.CW_TEST_URL === 'http://127.0.0.1:58900'
    ? 'http://127.0.0.1:58900' : 'http://127.0.0.1:18164') + '/';
(async()=>{
 const token=process.env.CW_ADMIN_TOKEN;
 delete process.env.CW_ADMIN_TOKEN;
 const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
 try {
   const p=await browser.newPage({viewport:{width:1440,height:1000}});
   p.setDefaultTimeout(13000);
   const errors=[];
   p.on('pageerror',e=>errors.push(e.name));
   await p.goto(base);
   assert.equal(p.url(),base);
   await p.fill('#token',token);await p.click('#login button');
   await p.click('#starterCards [data-mode=CHAT]');
   await p.waitForSelector('#settings');
   const key=await p.inputValue('#key');
   const model=await p.locator('#modelRef option').evaluateAll(xs=>xs.map(x=>x.value).find(x=>/^stream-.*@1$/.test(x)));
   assert.ok(model,'missing lab profile');
   await p.selectOption('#modelRef',model);
   await p.locator('#deliveryPanel summary').click();
   await p.selectOption('#deliveryMode','JSON');
   assert.equal(await p.inputValue('#deliveryAnswer'),'FINAL');
   assert.equal(await p.inputValue('#deliveryReasoning'),'FINAL');
   await p.selectOption('#deliverySteps','OFF');
   await p.fill('#deliveryMembers','delivery-demo');
   for(const width of [1440,390]){
      await p.setViewportSize({width,height:920});
      const layout=await p.evaluate(()=>[innerWidth,document.documentElement.scrollWidth,Array.from(document.querySelectorAll('#settings *')).filter(n=>n.getBoundingClientRect().right>innerWidth+1).slice(0,5).map(n=>[n.id,n.className])]);
      assert.ok(layout[1]<=width+1,'overflow '+JSON.stringify(layout));
   }
   await p.setViewportSize({width:1440,height:920});
   await p.click('[form=settings][value=publish]');
   const card=p.locator('#cards .card').filter({hasText:key});
   await card.getByRole('button',{name:'接口'}).click();
   await p.waitForSelector('#integration[open]');
   assert.ok((await p.innerText('#integrationExample')).includes('/invoke'),'missing invoke');
   const schema=JSON.parse(await p.locator('#integrationContract').textContent());
   assert.equal(schema.apiOutput.mode,'JSON');assert.equal(schema.apiOutput.steps,'OFF');
   assert.ok(!JSON.stringify(schema).includes('delivery-demo'));
   await p.click('#integration button');
   await card.getByRole('button',{name:'开始对话'}).click();
   await p.fill('#message','合成查单');await p.click('#send');
   await p.waitForSelector('#progress:text("completed")');
   assert.equal(await p.locator('.runProgress:visible').count(),0);
   assert.equal(await p.locator('.thinkingText').count(),1);
   assert.equal(await p.locator('#thread .bubble:not(.mine)').innerText(),'查单完成');
   // End a successful HTTP response early, even though the run has completed.
   // A single interruption should resume, persistent truncation should use /result.
   for(const cuts of [1,3]){
      let requests=0,results=0;
      const cursors=[];
      const track=request=>{
         const path=new URL(request.url()).pathname;
         if(request.method()==='POST'&&path.endsWith('/runs'))requests++;
         if(path.endsWith('/result'))results++;
      };
      p.on('request',track);
      await p.route('**/v1/runs/*/events',async route=>{
         cursors.push(Number(route.request().headers()['last-event-id']));
         if(cursors.length>cuts)return route.continue();
         const res=await route.fetch();
         const frames=(await res.text()).split(/\r?\n\r?\n/).filter(frame=>frame.startsWith('id: '));
         assert.ok(frames.length>2);
         await route.fulfill({status:200,contentType:'text/event-stream',body:frames[0]+'\n\n'});
      });
      const count=await p.locator('#thread .bubble:not(.mine)').count()+1;
      await p.fill('#message','合成查单断流 '+cuts);await p.click('#send');
      await p.waitForFunction(n=>document.querySelectorAll('#thread .bubble:not(.mine)').length===n
           &&document.querySelector('#progress').textContent.startsWith('completed'),count);
      p.off('request',track);
      await p.unroute('**/v1/runs/*/events');
      console.log('disconnects',cuts,'submissions',requests,'cursors',cursors,'results',results);
      assert.equal(requests,1);
      assert.equal(results,cuts===1?0:1);
      assert.deepEqual(cursors,cuts===1?[0,1]:[0,1,2]);
      assert.equal(await p.locator('.runProgress:visible').count(),0);
      assert.equal(await p.locator('.thinkingText').count(),count);
      assert.equal(await p.locator('.thinkingText').last().textContent(),'token-Atoken-B');
      assert.equal(await p.locator('#thread .bubble:not(.mine)').last().innerText(),'查单完成');
   }
   console.log('PASS SSE resume and aggregate fallback, one submit per turn, no duplicate text or hidden steps');
   const {invokeAgent}=await import('../integrations/agent/invoke.mjs');
   const opts={base,agent:key,input:{message:'合成接口联调'},idempotencyKey:crypto.randomUUID(),
      headers:new Headers({Authorization:'Bearer '+token})};
   const json=await invokeAgent({...opts,stream:false});
   assert.equal(json.run.answer,'查单完成');
   assert.equal(json.steps,undefined);
   assert.equal((await invokeAgent(opts)).run.runId,json.run.runId);
   await assert.rejects(invokeAgent({...opts,stream:true}),{status:406});
   console.log('PASS integration client, JSON replay and fixed-mode 406');
   await p.click('#nav [data-go=home]');
   await card.locator('.cloneDraft').click();await p.waitForSelector('#settings');
   assert.equal(await p.inputValue('#deliveryMode'),'JSON');
   assert.equal(await p.inputValue('#deliverySteps'),'OFF');
   assert.equal(await p.inputValue('#deliveryMembers'),'delivery-demo');
   assert.deepEqual(errors,[]);
   console.log('PASS new Agent, output settings, JSON-only, disabled steps, contract, chat, clone, mobile width');
 } finally {await browser.close();}
})().catch(e=>{console.error(e.name,e.message.split('\n')[0].slice(0,130));process.exitCode=1;});
