// Isolated lab only. Restore the initial limits after publishing a test revision.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const root='http://127.0.0.1:8186';
const headers={Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN};
const path=root+'/admin/governance';
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
 const p=await browser.newPage({viewport:{width:1366,height:940}});
 const errors=[];
 const current=async()=>(await p.request.get(path,{headers})).json();
 const old=await current();
 p.setDefaultTimeout(18000);
 p.on('pageerror',e=>errors.push(e.name));
 p.on('dialog',d=>d.accept());
 const fits=async()=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow');
 try{
   await p.goto(root);
   await p.fill('#token',process.env.CW_ADMIN_TOKEN);
   await p.click('#login button');
   await p.click('nav [data-go=governance]');
   await p.waitForSelector('#opsMetrics h2');
   await fits();
   assert.equal(await p.locator('#opsFields input').count(),13);
   await p.click('#opsVerify');
   await p.waitForFunction(()=>document.getElementById('opsAudit').textContent.includes('分桶一致'));
   await p.selectOption('#opsMode','VERIFY');
   await p.fill('#ops-tpm','888888');
   await p.click('#opsAdd');
   const fields=p.locator('#opsPrices .opsRate:last-child input');
   await fields.nth(0).fill('lab/once');
   await fields.nth(1).fill('1.123');
   await fields.nth(2).fill('3');
   await p.check('#opsCheaper');
   await p.click('#opsSave');
   await p.waitForFunction(n=>document.querySelector('#opsTitle').textContent.endsWith('v'+n),old.revision+1);
   const updated=await current();
   assert.equal(updated.config.prices['lab/once'].input,1123);
   assert.equal(updated.config.tpm,888888);
   assert.equal(updated.config.windowMode,'VERIFY');
   assert.equal(await p.inputValue('#opsMode'),'VERIFY');
   await p.selectOption('#opsWindow','15');
   await p.click('#opsRefresh');
   await p.waitForSelector('#opsRecent table');
   const [download]=await Promise.all([p.waitForEvent('download'),p.click('#opsExport')]);
   assert.ok(download.suggestedFilename().endsWith('.json'));
   const stream=await download.createReadStream();
   let data='';
   for await(const chunk of stream)data+=chunk;
   const bill=JSON.parse(data);
   assert.equal(bill.differenceNano,0);
   assert.ok(bill.entries.length>0);
   assert.ok(!data.includes(process.env.CW_ADMIN_TOKEN));
   await p.setViewportSize({width:390,height:844});await fits();
   assert.deepEqual(errors,[]);
   console.log('PASS 13 fields, tariff conversion, rules, alerts, ledger export, 1366 and 390 widths');
 }catch(e){
    console.error(e.name,e.message.split('Call log:')[0].replaceAll(process.env.CW_ADMIN_TOKEN,'***'),e.stack.match(/governance_ui_check.cjs:\d+/g),errors);
    process.exitCode=1;
 }finally{
   const head=await current();
   if(head.revision===old.revision+1){
     const r=await p.request.put(path,{headers,data:{expectedRevision:head.revision,enabled:true,config:old.config}});
     assert.equal(r.status(),200);
   }
   await browser.close();
 }
})();
