// Disposable project, two independent owner tabs exercising optimistic concurrency.
'use strict';
const {chromium}=require('playwright');
const assert=require('node:assert/strict');

(async()=>{
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  const root='http://127.0.0.1:8186',path=root+'/admin/launch';
  const pages=[],errors=[];
  const headers={Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN};
  const session=await browser.newContext();
  const current=async()=> (await session.request.get(path,{headers})).json();
  const old=await current();
  try{
    for(let i=0;i<2;i++){
      const p=await session.newPage();
      p.setDefaultTimeout(13000);
      p.on('pageerror',e=>errors.push(e.message));
      await p.setViewportSize({width:i?390:1366,height:i?844:900});
      await p.goto(root);
      await p.fill('#token',process.env.CW_ADMIN_TOKEN);
      await p.click('#login button');
      if(i)await p.click('#toggleNav');
      await p.click('nav [data-go=production]');
      await p.waitForSelector('#launchForm:visible');
      pages.push(p);
    }
    const [p,q]=pages;
    const fits=async p=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    await p.fill('#launch-threshold','2');
    await p.click('#addLibrary');
    await p.fill('#launchLibraries [name=kb]','pilot');
    await p.fill('#launchLibraries [name=storageMB]','1.25');
    await p.click('#addTeam');
    await p.fill('#launchTeams [name=user]','north-user');
    await p.fill('#launchTeams [name=team]','north');
    await p.click('#addRoute');
    await p.selectOption('#launchRoutes [name=mode]','team');
    await p.fill('#launchRoutes [name=match]','north');
    await p.selectOption('#launchRoutes [name=agent]',{index:1});
    await fits(p);
    await p.click('#launchForm button[type=submit]');
    await p.locator('#launchTitle').filter({hasText:'v'+(old.revision+1)}).waitFor();
    const stored=await current();
    assert.equal(stored.config.libraries.pilot.storageMB,1.25);
    assert.equal(stored.config.routes[0].team,'north');
    assert.equal(stored.config.mcp.threshold,2);
    const conflict=q.waitForResponse(r=>r.url()===path && r.request().method()==='PUT');
    await q.click('#launchForm button[type=submit]');
    assert.equal((await conflict).status(),409);
    await q.click('#launchReload');
    await q.waitForSelector('#launchTeams [name=team]');
    await fits(q);
    await q.click('#launchRoutes button');
    assert.equal(await q.locator('#launchRoutes .launchRow').count(),0);
    assert.deepEqual(errors,[]);
    console.log('PASS launch form, structured rules, 2 tabs, stale revision 409, reload, removal, 1366 and 390 widths');
  } finally {
    try{
      const latest=await current();
      if(latest.revision===old.revision+1){
        const response=await session.request.put(path,{headers,data:{expectedRevision:latest.revision,enabled:true,config:old.config}});
        assert.ok(response.ok());
      }
    } finally {await browser.close();}
  }
})().catch(e=>{console.error(e);process.exitCode=1;});
