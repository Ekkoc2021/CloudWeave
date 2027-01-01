'use strict';
// Read-only offline QA. No API, account, network or screenshots required.
const assert=require('node:assert/strict');
const fs=require('node:fs');
const {resolve}=require('node:path');
const {pathToFileURL}=require('node:url');
const {chromium}=require('playwright');
const doc=name=>resolve(__dirname,'../docs',name);
const url=pathToFileURL(doc('interview.html')).href;
const before=require('../docs/verification/quality-soak-original.json');
const after=require('../docs/verification/quality-soak.json');
const bench=require('../docs/verification/quality-compare.json').aggregateMs;
const live=require('../docs/verification/quality-live.json');

async function check(browser) {
  const page=await browser.newPage({viewport:{width:1440,height:910}});
  page.setDefaultTimeout(6000);
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route(/^https?:/,r=>{errors.push('network request');return r.abort();});
  await page.goto(url);
  const by=id=>page.locator('#'+id);
  const text=id=>by(id).innerText();
  const pick=(id,n=0)=>by(id).locator('button').nth(n).click();
  const go=async id=>{
    await page.click('nav a[href="#'+id+'"]');
    await by(id).waitFor();
  };
  const links=await page.evaluate(()=>{
    const ids=[...document.querySelectorAll('[id]')].map(n=>n.id);
    if(ids.length!==new Set(ids).size)throw Error('duplicate id');
    return [...new Set([...document.links].map(a=>a.getAttribute('href')))];
  });
  for (const href of links){
    const [file,id]=href.split('#');
    assert.ok(['','architecture-lab.html','guide.html','learn.html','quality-center.html','telecom-identity.html','operations-lab.html'].includes(file));
    if(file==='learn.html'&&!fs.existsSync(doc(file)) && process.env.CW_DRILL_STANDALONE==='1')continue;
    const source=fs.readFileSync(doc(file||'interview.html'),'utf8');
    if(id&&file!=='learn.html')assert.ok(source.includes('id="'+id+'"'),href);
  }
  assert.equal(await text('score'),'0 / 6');
  const scenarios=await by('case').locator('option').evaluateAll(options=>options.map(item=>item.value));
  assert.deepEqual(scenarios,['access','duty','stream','gate']);
  for(const scenario of scenarios) {
    const follow=new Set();
    for(const path of [0,1]){
      await by('case').selectOption(scenario);
      await by('restart').click();
      for(let i=0;i<3;i++){
        if(i===1)follow.add(await text('question'));
        await by('oral').fill('只谈合成场景');
        await by('timer').click();
        await pick('choices',path);
        assert.ok((await text('answer')).length>12);
        await by('rubric').locator('input').first().check();
        await by('nextQuestion').click();
      }
      assert.match(await text('result'),/自评覆盖 3\/9/);
    }
    assert.equal(follow.size,2);
  }

  await go('board');
  await by('validateBoard').click();
  assert.match(await text('boardFeedback'),/还缺 9/);
  const arrange=async keys=>{
    for(const key of keys)await page.click('#nodes [data-step="'+key+'"]');
    await by('validateBoard').click();
  };
  await arrange(['vote','ticket','request','dedup','check','queued','worker','stream','result']);
  assert.match(await text('boardFeedback'),/独立审批必须/);
  await page.click('#path [data-step=vote] button:nth-child(2)');
  await by('validateBoard').click();
  assert.match(await text('boardFeedback'),/依赖成立/);
  await page.click('#path [data-step=result] button:last-child');
  await arrange(['result']);
  await by('clearBoard').click();
  await arrange(['ticket','vote','request','dedup','check','queued','stream','worker','result']);
  assert.match(await text('boardFeedback'),/依赖成立/);

  await go('incident');
  for(const [index,ok] of [2,0,1].entries()){
    await by('incidentPicker').selectOption({index});
    await pick('fixes',ok);
    assert.match(await text('fixReview'),/证据还不够/);
    for(let i=0;i<3;i++)await pick('signals',i);
    await pick('fixes',(ok+1)%3);
    assert.match(await text('fixReview'),/缺少支撑/);
    await pick('fixes',ok);
    assert.match(await text('fixReview'),/处置合理/);
  }
  await go('decision');
  for(const [i,answer] of [1,2,0,1].entries()){
    await pick('decisions',i);
    await pick('alternatives',(answer+1)%3);
    assert.match(await text('tradeReview'),/限制条件/);
    await pick('alternatives',answer);
    assert.match(await text('tradeReview'),/符合本题/);
    assert.equal(await by('tradeNotes').locator('dt').count(),3);
  }

  await go('capacity');
  await by('inflight').click();
  assert.match(await text('inflightResult'),/12 个平均在途/);
  await by('arrival').fill('6');
  assert.equal(await text('inflightResult'),'');
  await by('inflight').click();
  assert.match(await text('inflightResult'),/9 个平均在途/);
  await by('elapsedMean').fill('0');
  await by('inflight').click();
  assert.match(await text('inflightResult'),/耗时需/);
  for(const [i,data] of [before,after].entries()){
    const cells=await by('baselines').locator('tr').nth(i).locator('td').allTextContents();
    const {success,p99}=data.summary;
    const elapsed=data.windows.at(-1).offset;
    assert.deepEqual(cells.slice(1).map(Number),[success,data.outcomes.AssertionError||0,elapsed,Number((success/elapsed).toFixed(2)),p99]);
    await by('baseline').selectOption(i?'reuse':'original');
    await by('tpm').fill('9000000');
    await by('guess').fill('0');
    await page.click('#budget button.primary');
    assert.match(await text('mathReview'),/再算一次/);
    const answer=Math.floor(success*60/elapsed*.7/2);
    await by('guess').fill(String(answer));
    await page.click('#budget button.primary');
    assert.match(await text('mathReview'),/计算正确/);
    assert.ok((await text('mathReview')).includes('实测完成速率'));
  }
  await by('restore').click();
  await by('guess').fill('87');
  await page.click('#budget button.primary');
  assert.match(await text('mathReview'),/计算正确.*87/);
  assert.match(await text('mathReview'),/超出预算/);
  await by('tokens').fill('0');
  await by('showCalc').click();
  assert.match(await text('clue'),/请检查/);
  assert.equal(await by('mathReview').textContent(),'');
  await by('restore').click();

  await go('story');
  await page.click('#speechForm button.primary');
  assert.match(await text('storyFeedback'),/还没有|还有内容/);
  await by('business').fill('脚本安全测试 <button id="evil">不能渲染</button>');
  await by('choice').fill('保留对象权限与独立审批');
  await by('boundary').fill('还要在真实网关验收');
  await page.click('#speechForm button.primary');
  assert.match(await text('storyFeedback'),/确认个人贡献/);
  await by('proof').selectOption({index:1});
  for(const row of [bench.off,bench.on]){
    for(const m of ['json','sse'])assert.ok((await text('citation')).includes(String(row[m][2])));
  }
  await by('proof').selectOption({index:2});
  assert.ok(live.negativeBlocked && live.batches[0].completed===4 && live.batches[0].passed);
  assert.match(await text('citation'),/四道合成题/);
  await by('honest').check();
  await page.click('#speechForm button.primary');
  assert.equal(await by('evil').count(),0);
  assert.match(await text('speech'),/脚本安全测试/);
  await by('pitchToggle').click();
  await page.waitForFunction(()=>document.getElementById('pitchTime').textContent!=='00:00');
  await by('pitchEnd').click();
  assert.match(await text('pitchReview'),/本次口述/);
  assert.equal(await text('score'),'6 / 6');
  await by('boundary').fill('已在全公司上线');
  assert.equal(await by('honest').isChecked(),false);
  assert.equal(await by('pitch').isVisible(),false);
  await by('honest').check();
  await page.click('#speechForm button.primary');
  assert.match(await text('storyFeedback'),/越界/);

  const ids=['mock','board','incident','decision','capacity','story'];
  for(const width of [1440,960,390,320]){
    await page.setViewportSize({width,height:850});
    for(const id of ids){
      await go(id);
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),id+' overflow '+width);
    }
  }
  for(const id of ids){
    await page.goto(url+'?verify='+id+'#'+id);
    await by(id).waitFor();
    assert.equal(await text('score'),'0 / 6');
    assert.equal(await by('oral').inputValue(),'');
    assert.equal(await by('business').inputValue(),'');
  }
  assert.deepEqual(errors,[]);
  console.log('PASS 4 branching interviews, timer, 2 valid orders, dependency errors, 3 incidents, 4 trade-offs, 2 capacity baselines, expression drill, deep links, 1440/960/390/320, offline');
}

(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{await check(browser);}finally{await browser.close();}
})().catch(error=>{console.error(error);process.exitCode=1;});
