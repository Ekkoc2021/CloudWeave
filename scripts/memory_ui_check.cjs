// Disposable server + test-resilience.json + local model fixture. No credentials logged.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const root='http://127.0.0.1:8186';
const id='memo-'+Date.now().toString(36);
const errors=[];
async function check(browser){
 const p=await browser.newPage({viewport:{width:1366,height:920}});
 p.setDefaultTimeout(17000);
 p.on('pageerror',e=>errors.push(e.name));
 p.on('dialog',d=>d.accept());
 const headers={Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN};
 const res=await p.request.put(root+'/admin/models/'+id,{headers,data:{
   expectedRevision:0,enabled:true,config:{name:id,kind:'CHAT',model:'ok',provider:'lab',tools:false,
   streaming:false,maxTokens:256}}});
 assert.equal(res.status(),200);
 const click=s=>p.click('#'+s), fill=(s,v)=>p.fill('#'+s,v), select=(s,v)=>p.selectOption('#'+s,v);
 const ready=s=>p.waitForSelector('#'+s);
 const fits=async()=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
 await p.goto(root);
 await fill('token',process.env.CW_ADMIN_TOKEN);
 await click('login button');
 await ready('home');
 await click('nav [data-go=memories]');
 await fill('memoryKey',id);
 await fill('memoryName','线路交接');
 await select('memoryMode','WINDOW');
 assert.equal(await p.isVisible('#structuredFields'),false);
 await select('memoryMode','SHADOW');
 await ready('shadowFields');
 await select('memoryMode','STRUCTURED');
 await fill('memReady','68');
 assert.match(await p.innerText('#budgetPreview'),/递增/);
 await fill('memReady','85');
 await fill('tokenBudget','512');
 await fill('anchorEvery','1');
 await click('memoryForm .primary');
 await ready('memoryVersions .row');
 await fill('memoryName','交接二版');
 await click('memoryForm .primary');
 await ready('memoryVersions .row:nth-child(2)');
 await p.setViewportSize({width:390,height:844});
 await fits();
 await click('toggleNav');
  await click('nav [data-go=edit]');
 await fill('key',id);
 await fill('name',id);
 await fill('instructions','依据本人历史记录作答');
 await select('mode','CHAT');
 await click('expandAll');
 await fill('historyTurns','0');
 assert.ok(!await p.isVisible('#memoryRef'));
 await fill('historyTurns','2');
 await select('memoryRef',id+'@1');
 await select('modelRef',id+'@1');
 await p.click('button[form=settings][value=publish]');
 await ready('home');
 await p.locator('.card').filter({hasText:id}).getByText('开始对话').click();
 for(const msg of ['目标：CWM708','MEMORY_READ']){
   await fill('message',msg);
   await click('send');
   await ready('send:visible');
 }
 await ready('contextReport:has-text("目标提醒")');
 assert.ok((await p.textContent('#contextReport')).includes(id+'@1'));
 assert.ok((await p.locator('.bubble:not(.mine)').last().textContent()).includes('CWM708'));
 await fits();
 const run=(await p.textContent('#progress')).split(' · ')[1];
 await click('runTrace');
 await ready('runTimeline:has-text("CHAT")');
 assert.ok(!(await p.textContent('#runTimeline')).includes('CWM708'));
 await click('clearMemory');
 await p.waitForSelector('#contextPanel',{state:'hidden'});
 assert.equal((await p.request.get(root+'/v1/runs/'+run,{headers})).status(),404);
 assert.equal(await p.locator('#thread .bubble').count(),0);
 assert.deepEqual(errors,[]);
 console.log('PASS template v1/v2, threshold preview, profile binding, anchor, two turns, purge and mobile 390px');
}
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
 try{await check(browser);}
 catch(e){console.error(e.name,e.message.split('Call log:')[0].replaceAll(process.env.CW_ADMIN_TOKEN,'***'),e.stack.match(/memory_ui_check.cjs:\d+/g),errors);process.exitCode=1;}
 finally{await browser.close();}
})();
