// Four independent browser contexts against synthetic, isolated loopback only.
'use strict';
const assert=require('node:assert/strict');
const { chromium }=require('playwright');
const {randomUUID}=require('node:crypto');
const base=process.env.CW_TEST_URL, token=process.env.CW_ADMIN_TOKEN;
const root=base+'/admin/evaluations';
async function main(){
  assert.ok(/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(base)&&process.env.CW_SOAK==='isolated');
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  const errors=[];
  try{
    async function login(key){
      const page=await browser.newPage({viewport:{width:1366,height:910}});
      page.setDefaultTimeout(12000);
      page.on('pageerror',e=>errors.push(e.name));
      await page.goto(base);
      await page.fill('#token',key);
      await page.click('#login button');
      await page.waitForSelector('#home');
      await page.click('[data-go=evaluations]');
      await page.click('[data-step=evBlind]');
      await page.waitForSelector('#evBallotIdentity:not(:empty)');
      return page;
    }
    const owner=await login(token);
    for(const selector of ['[id]','script[src]']){
      const names=await owner.locator(selector).evaluateAll(nodes=>nodes.map(n=>n.id||n.src));
      assert.equal(names.length,new Set(names).size);
    }
    const post=async(path,data)=>{
      const res=await owner.request.post(root+path,{data,headers:{Authorization:'Bearer '+token,
        'Idempotency-Key':randomUUID()},maxRedirects:0});
      assert.equal(res.status(),200);
      return res.json();
    };
    const suite=await post('/suites',{key:'blind-'+randomUUID(),name:'hidden-suite',expectedRevision:0,
      questions:[{id:'hidden-case',message:'合成工单已收到，状态如何？',expected:['受理中'],reference:'hidden-gold',abstain:false}],
      policy:{minScore:.8,minCoverage:1,maxDrop:.05,maxP95Ms:5000,maxCostNano:1000000,
        requiredMetrics:['execution','task','abstention']}});
    const job=await post('/jobs',{suiteId:suite.id,name:'hidden-job',priority:0,traces:[
      {id:'hidden-case',answer:'已完结',abstained:false,latencyMs:25,tokens:9,costNano:50,status:'completed'}]});
    for(let i=0;i<60;i++){
      const res=await owner.request.get(root+'/jobs/'+job.id,{headers:{Authorization:'Bearer '+token},maxRedirects:0});
      assert.equal(res.status(),200);
      const record=(await res.json()).job;
      assert.equal(record.mode,'REPLAY');
      if(record.status==='COMPLETED')break;
      assert.ok(i<59 && ['QUEUED','RUNNING'].includes(record.status));
      await new Promise(resolve=>setTimeout(resolve,150));
    }
    await owner.click('#evBlind summary');
    async function start(){
      await owner.fill('#evBallotJob',job.id);
      for(const [i,[user,client]] of [['inspector','audit'],['tester','qa'],['arbiter','panel']].entries()){
        await owner.fill('#evBallotName'+i,user);await owner.fill('#evBallotGrant'+i,client);
      }
      await owner.check('#evBallotConsent');
      const response=owner.waitForResponse(r=>r.url()===root+'/blind'&&r.request().method()==='POST');
      await owner.click('#evBallotStart button');
      const reply=await response;
      if(reply.status()!==200)console.log(reply.status(),(await reply.json()).message,reply.request().postDataJSON().jobId===job.id);
      assert.equal(reply.status(),200);
      const {id}=await reply.json();
      assert.ok(id);
      await owner.locator('#evBallotList button').filter({hasText:id}).waitFor();
      return id;
    }
    const cancelled=await start();
    await owner.locator('#evBallotList button').filter({hasText:cancelled}).click();
    owner.once('dialog',d=>d.accept());
    await owner.click('#evBallotTask button');
    await owner.locator('#evBallotList button').filter({hasText:cancelled}).filter({hasText:'已撤销'}).waitFor();
    const id=await start();
    for(const [t,score] of [['CW_REVIEW_TOKEN','3'],['CW_RATER_TOKEN','4'],['CW_ARBITER_TOKEN','2']]){
      const page=await login(process.env[t]);
      await page.locator('#evBallotList button').filter({hasText:id}).click();
      await page.waitForSelector('#evBallotTask select');
      const text=await page.locator('#evBallotTask').innerText();
      assert.ok(!text.includes('hidden-')&&text.includes('已完结')&&!text.includes(job.id));
      await page.selectOption('#evBallotTask select',score);
      await page.click('#evBallotTask button');
      await page.locator('#evBallotList button').filter({hasText:id}).filter({hasText:'已交卷'}).waitFor();
      await page.close();
    }
    await owner.locator('#evBallotList button').filter({hasText:id}).click();
    await owner.waitForSelector('#evBallotTask .evCue');
    assert.match(await owner.locator('#evBallotTask').innerText(),/仲裁 2.*未通过/);
    await owner.setViewportSize({width:390,height:840});
    assert.ok(await owner.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+2));
    assert.deepEqual(errors,[]);
    console.log('PASS 4 isolated identities, cancelled assignment, private tasks, adjudication and mobile report');
  }finally{await browser.close();}
}
main().catch(err=>{console.error(err.name,err.message.split('\n')[0].slice(0,140),err.stack.match(/evaluation_blind_ui.cjs:\d+/g));process.exitCode=1;});
