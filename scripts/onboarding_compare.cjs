'use strict';

// Disposable fixture with no published agents or preconfigured models. Do not run on shared data.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {CW_TEST_URL:base,CW_ADMIN_TOKEN:owner,CW_SOAK:mode,CW_CHROME:chrome}=process.env;
const headers={Authorization:'Bearer '+owner,'Content-Type':'application/json'};
const lab='ux-bench';
let phase='setup';
async function read(path){
  const r=await fetch(base+'/admin/'+path,{headers,redirect:'error'});
  assert.ok(r.ok);
  return r.json();
}
async function compare(browser){
  assert.equal((await read('agents')).length,0);
  assert.equal((await read('models')).length,0);
  const response=await fetch(base+'/admin/models/'+lab,{method:'PUT',headers,redirect:'error',
    body:JSON.stringify({expectedRevision:0,enabled:true,config:{name:'本地对照',provider:'lab',
      model:'ok',kind:'CHAT',maxTokens:256,tools:false,streaming:false}})});
  assert.ok(response.ok);
  const page=await browser.newPage({viewport:{width:1440,height:920}});
  page.setDefaultTimeout(9000);
  const writes=[];
  await page.route('**/*',route=>{
    const req=route.request();
    if(req.method()==='GET')return route.continue();
    const path=new URL(req.url()).pathname;
    const op=req.method()+' '+path;
    writes.push(op);
    if(/^(POST \/admin\/agents\/[\w.-]+\/preflight|PUT \/admin\/agents\/[\w.-]+)$/.test(op))
      return route.continue();
    return route.abort();
  });
  await page.goto(base);
  await page.fill('#token',owner);
  await page.click('#login button');
  await page.waitForSelector('#home');
  const samples={demo:[],guided:[],expert:[]};
  const paths=Object.keys(samples);
  let instructions;
  for(let round=0;round<=9;round++){
    for(let offset=0;offset<3;offset++){
      phase=paths[(round+offset)%3];
      if(phase!=='demo')await page.fill('#quickPrompt',instructions);
      const start=performance.now();
      if(phase==='demo'){
        await page.click('#guideDemo');
      }else if(phase==='guided'){
        await page.click('#guideNew');
        for(const name of ['下一步','预检配置','保存为新草稿']){
          await page.locator('#gdNext').filter({hasText:name}).click();
        }
      }else{
        await page.click('#quickExpert');
        await page.selectOption('#modelRef',lab+'@1');
        await page.click('#studioPreview');
        await page.locator('#studioStatus').filter({hasText:'预检通过'}).waitFor();
        await page.click('button[form=settings][type=submit]:not([value])');
      }
      await page.waitForSelector('#edit:not([hidden]) #key[readonly]');
      const ms=Math.round(performance.now()-start);
      const key=await page.inputValue('#key');
      const agent=await read('agents/'+key);
      assert.deepEqual(writes.splice(0),['POST /admin/agents/'+key+'/preflight','PUT /admin/agents/'+key]);
      assert.ok(!agent.activeId&&agent.revision===1&&agent.spec.mode==='CHAT');
      assert.equal(agent.spec.modelRef,lab+'@1');
      instructions??=agent.spec.instructions;
      assert.equal(agent.spec.instructions,instructions);
      if(round)samples[phase].push(ms);
      await page.click('#edit [data-go=home]');
      await page.waitForSelector('#home');
    }
  }
  assert.equal((await read('agents')).length,30);
  console.log(JSON.stringify({metric:'first click to revision 1 visible (ms), input prefilled',warmup:1,samples}));
}
(async()=>{
  assert.ok(mode==='isolated'&&owner&&/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(base));
  const browser=await chromium.launch({headless:true,executablePath:chrome});
  try{await compare(browser);}finally{await browser.close();}
})().catch(e=>{
  console.error('FAIL',phase,e.name,e.stack?.match(/onboarding_compare\.cjs:\d+/)?.[0]);
  process.exitCode=1;
});
