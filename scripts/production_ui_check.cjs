const {chromium}=require('playwright');
const assert=require('node:assert/strict');
(async()=>{
 const env=process.env;
 const browser=await chromium.launch({executablePath:env.CW_CHROME,headless:true});
 const p=await browser.newPage({viewport:{width:1366,height:900}});
 const errors=[];
 p.on('pageerror',e=>errors.push(e.name));
 p.setDefaultTimeout(16000);
 p.on('dialog',d=>d.accept());
 const root='http://127.0.0.1:8186';
 const headers={Authorization:'Bearer '+env.CW_ADMIN_TOKEN};
 const guard=root+'/admin/guard';
 const original=await (await p.request.get(guard,{headers})).json();
 const fits=async()=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
 try{
   await p.goto(root);
   await p.fill('#token',env.CW_ADMIN_TOKEN);
   await p.click('#login button');
   await p.click('nav [data-go=production]');
   await p.waitForSelector('#instancePanel:visible');
   await p.selectOption('#rollKey',env.CW14_APP);
   await p.locator('#rollVersion').filter({hasText:'草稿 v2'}).waitFor();
   await p.fill('#rollMin','1');
   await p.fill('#rollWeight','40');
   await p.click('#rollActions .primary');
   await p.locator('#rollVersion').filter({hasText:'灰度中'}).waitFor();
   await p.fill('#rollWeight','55');
   await p.locator('#rollActions button').filter({hasText:'调整比例'}).click();
   await p.locator('#rollState').filter({hasText:'55%'}).waitFor();
   await p.locator('#rollActions button').filter({hasText:'停止灰度'}).click();
   await p.locator('#rollVersion').filter({hasText:'手动停止'}).waitFor();
   await p.selectOption('#riskMode','BLOCK');
   await p.check('#boxEnabled');
   await p.fill('#riskWords','仅用于界面验证');
   await p.click('#guardForm button');
   await p.locator('#guardTitle').filter({hasText:'v'+(original.revision+1)}).waitFor();
   const saved=await (await p.request.get(guard,{headers})).json();
   assert.equal(saved.config.injection,'BLOCK');
   assert.equal(saved.config.isolatedTools,true);
   await fits();
   await p.setViewportSize({width:390,height:844});
   await fits();
   await p.click('#toggleNav');
   await p.click('#flowsNav');
   await p.click('#flowDesign');
   await p.click('#flowSample');
   await p.locator('[data-node=n3] b').click();
   await p.locator('#flowInspector select').first().waitFor();
   await p.locator('#flowInspector select').filter({has:p.locator('option[value=PAUSE_SCHEDULE]')}).selectOption('PAUSE_SCHEDULE');
   await p.fill('[data-prop=target]','daily-check');
   await p.fill('[data-prop=version]','1');
   await fits();
   await p.locator('#flowInspector select').filter({has:p.locator('option[value=EXPORT_REPORT]')}).selectOption('EXPORT_REPORT');
   await p.waitForSelector('[data-prop=review]');
   assert.equal(await p.locator('[data-prop=target]').count(),0);
   assert.deepEqual(errors,[]);
   console.log('PASS Chrome guard, rollout start/weight/stop, approval action editing, 1366 and 390 layouts');
 }catch(e){console.error('notice:',await p.textContent('#notice'));throw e;}
 finally{
    const current=await (await p.request.get(guard,{headers})).json();
    if(current.revision===original.revision+1){
      const reset=await p.request.put(guard,{headers,data:{expectedRevision:current.revision,enabled:true,config:original.config}});
      assert.ok(reset.ok());
    }
    await browser.close();
 }
})().catch(e=>{console.error(e);process.exitCode=1;});
