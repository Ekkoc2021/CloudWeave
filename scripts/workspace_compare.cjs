'use strict';

// Same browser, same project, no saving, no model call. Alternate entry points each round.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {CW_TEST_URL:origin,CW_SOAK:mode,CW_ADMIN_TOKEN:owner,CW_CHROME:exe}=process.env;
if(origin!=='http://127.0.0.1:18357'||mode!=='isolated'||!owner)throw Error('Requires isolated test fixture');
(async()=>{
  const browser=await chromium.launch({executablePath:exe,headless:true});
  try{
    const page=await browser.newPage({viewport:{width:1440,height:920}});
    page.setDefaultTimeout(15000);
    page.on('dialog',d=>d.accept());
    await page.goto(origin);
    await page.fill('#token',owner);
    await page.click('#login button');
    await page.waitForSelector('#home');
    const samples={blank:[],chatTemplate:[],instructions:[]};
    const names=Object.keys(samples);
    const selectors=['#home [data-go=edit]','#starterCards [data-mode=CHAT]','#quickForm button'];
    for(let round=0;round<10;round++){
      for(let i=0;i<names.length;i++){
        const ix=(round+i)%3;
        if(ix===2)await page.fill('#quickPrompt','你是专线受理专员，按已核实材料回答问题。');
        const start=performance.now();
        await page.click(selectors[ix]);
        await page.waitForSelector('#settings');
        const ms=Math.round(performance.now()-start);
        if(round>0)samples[names[ix]].push(ms);
        assert.equal((await page.inputValue('#instructions')).length>0,ix!==0);
        if(ix!==0)assert.ok(await page.inputValue('#key'));
        await page.click('#edit [data-go=home]');
        await page.waitForSelector('#home');
      }
    }
    console.log(JSON.stringify({metric:'click to visible editor (ms)',warmup:1,samples}));
  }finally{await browser.close();}
})().catch(e=>{console.error(e.message.split('\n')[0]);process.exitCode=1;});
