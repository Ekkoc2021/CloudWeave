// Run after studio_check.py in the disposable loopback lab.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const root='http://127.0.0.1:8186';
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
 const page=await browser.newPage({viewport:{width:1366,height:900}});
 const errors=[];
 page.on('pageerror',e=>errors.push(e.message));
 page.setDefaultTimeout(15000);
 const by=id=>page.locator('#'+id);
 const fits=async()=>assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow');
 const saveSample=async()=>{
   await by('testMessage').fill('STUDIO21 专线');
   await by('testInputs').fill(JSON.stringify({workOrderId:'WO-21',page:2,filter:{regions:['west']}}));
 };
 try{
   await page.goto(root);
   assert.equal(await page.locator('[id]').evaluateAll(nodes=>new Set(nodes.map(n=>n.id)).size===nodes.length),true);
   await by('token').fill(process.env.CW_ADMIN_TOKEN);
   await page.click('#login button');
   await page.click('nav [data-go=edit]');
   const headers={Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN};
   const drafts=await (await page.request.get(root+'/admin/agents',{headers})).json();
   let selected;
   for(const {agentKey} of drafts.filter(d=>d.agentKey.startsWith('deferred-'))){
     const info=await (await page.request.get(root+'/admin/agents/'+agentKey,{headers})).json();
     if(info.spec?.studio?.skills?.length===2){selected=agentKey;break;}
   }
   assert.ok(selected);
   await by('drafts').locator('button').filter({hasText:selected}).click();
   await page.waitForSelector('#studioRoutes .cwRoute');
   assert.equal(await by('studioRoutes').locator('.cwRoute').count(),2);
   assert.ok((await by('promptTemplate').inputValue()).includes('{{input.workOrderId}}'));
   await saveSample();
   await by('studioPreview').click();
   await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.includes('预检通过'));
   await by('studioRun').click();
   await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.startsWith('completed'));
   assert.ok((await by('studioTimeline').innerText()).includes('biz_bundle'));
   assert.ok((await by('studioTrace').textContent()).includes('citations'));
   assert.equal(JSON.parse(await by('studioAnswer').textContent()).answer,'OK [1]');
   await by('debugHistory').locator('summary').click();
   await by('studioReplay').click();
   await page.waitForFunction(()=>document.querySelector('#studioStatus').textContent.startsWith('completed'));
   await fits();
   await page.setViewportSize({width:390,height:840});await fits();
   await by('new').click();
   await page.waitForFunction(()=>document.querySelector('#key').value==='');
   await by('key').fill('visual-'+Date.now());
   await by('name').fill('表单回归');
   await by('instructions').fill('按业务参数回答');
   await by('expandAll').click();
   await by('studioContracts').locator('summary').click();
   await by('fieldName').fill('orderId');await by('upsertField').click();
   assert.equal(await by('inputNames').inputValue(),'orderId');
   await by('variables').locator('button').first().click();
   await by('outputExample').click();
   await by('studioAddSkill').click();
   await by('studioRoutes').locator('button').first().click();
   await fits();
   await page.locator('button[form=settings][type=submit]:not([value=publish])').first().click();
   await page.waitForFunction(()=>document.querySelector('#key').readOnly);
   assert.ok(JSON.parse(await by('inputSchema').inputValue()).properties.orderId);
   await by('toggleNav').click();
   await page.click('nav [data-go=capabilities]');
   await page.locator('#httpCenter summary').first().click();
   await by('httpDocument').fill(JSON.stringify({swagger:'2.0',paths:{'/tickets/{workOrderId}':{get:{
      parameters:[{name:'workOrderId',in:'path',required:true,type:'string'}]}}}}));
   await by('httpImport').click();
   await page.waitForFunction(()=>document.querySelector('#httpNote').textContent.includes('匹配 1'));
   assert.equal(JSON.parse(await by('httpSchema').inputValue()).required[0],'workOrderId');
   await fits();await page.setViewportSize({width:1366,height:940});await fits();
   assert.deepEqual(errors,[]);
   console.log('PASS draft fields, 2 skills, preflight, live trace, replay, Swagger 2, 1366 and 390 widths');
 }catch(e){
   console.log('UI diagnostics',errors.slice(0,2),await by('studioStatus').textContent(),await by('notice').textContent());
   throw e;
 }finally{await browser.close();}
})().catch(e=>{console.error(e.message);process.exitCode=1;});
