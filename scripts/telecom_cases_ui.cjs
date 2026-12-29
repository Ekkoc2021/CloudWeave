'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const fs = require('node:fs');
const {pathToFileURL} = require('node:url');
const {chromium} = require('playwright');
const docs = path.resolve(__dirname, '../docs');
const book = 'telecom-cases.html';

async function layout(page) {
  const report = await page.evaluate(() => ({
    actual: document.documentElement.scrollWidth,
    width: innerWidth,
    clipped: [...document.querySelectorAll('button, output')].filter(
      n => n.scrollWidth > n.clientWidth+2 && n.clientWidth).map(n => n.textContent.slice(0,30))
  }));
  assert.ok(report.actual <= report.width+1, page.url()+' '+JSON.stringify(report));
  assert.deepEqual(report.clipped, []);
}

async function links(page) {
  const ids = await page.locator('[id]').evaluateAll(nodes => nodes.map(n => n.id));
  assert.equal(new Set(ids).size,ids.length);
  const refs = await page.locator('a[href]').evaluateAll(nodes => nodes.map(n => n.getAttribute('href')));
  for (const link of refs) {
    const [name,anchor] = link.split('#');
    if (!name) {
      assert.ok(ids.includes(anchor),link);
      continue;
    }
    const dest = path.resolve(docs,name);
    assert.ok(fs.statSync(dest).isFile(),link);
    if (anchor) assert.ok(fs.readFileSync(dest,'utf8').includes('id="'+anchor+'"'),link);
  }
}

async function practice(page) {
  const text = id => page.locator('#'+id).innerText();
  const pick = (attr,value) => page.click('[data-'+attr+'="'+value+'"]');
  assert.equal(await page.locator('#utterance option').count(),8);
  assert.match(await text('sentence'),/无法保证/);
  await pick('vote','1');
  assert.match(await text('homeResult'),/一致.*误拦/);
  await page.selectOption('#utterance','equivalent');
  assert.match(await text('homeResult'),/先按/);
  await pick('vote','0');
  assert.match(await text('homeResult'),/一致.*漏放/);
  await page.selectOption('#utterance','reverse');
  await pick('vote','1');
  assert.match(await text('homeResult'),/再看.*后半句/);

  const json = async id => JSON.parse(await page.locator('#'+id).textContent());
  const plan = await json('flowPlan');
  assert.deepEqual(Object.keys(plan),['flowId','plan']);
  assert.deepEqual(plan.plan.path.map(x=>x.id),['route','fan','approval','pause','summary']);
  assert.deepEqual((await json('suitePolicy')).requiredMetrics,['execution','task','abstention']);
  assert.equal((await json('ragSpec')).topK,3);
  assert.equal(await page.locator('#question option').count(),12);
  assert.equal((await json('quiz')).abstain,true);
  assert.deepEqual((await json('quiz')).sources,[]);
  assert.match(await text('found'),/east-basic.*没有依据/);
  assert.match(await text('candidates'),/12小时/);
  await pick('arm','topic');
  assert.match(await text('found'),/没有依据/);
  await pick('arm','entity');
  assert.match(await text('found'),/正确拒答/);
  assert.match(await text('reason'),/不匹配 × 3/);
  assert.equal(await text('candidates'),'');
  await page.selectOption('#question','alias');
  assert.match(await text('found'),/4小时.*首条正确/);
  assert.deepEqual((await json('quiz')).sources,['tele-lines-demo/east-gold']);
  assert.deepEqual((await json('quiz')).expected,['4小时']);
  const sources = await text('candidates');
  await pick('arm','hot');
  assert.equal(await text('candidates'),sources);
  await page.selectOption('#question','two-zones');
  assert.match(await text('reason'),/歧义 × 5/);
  assert.equal(await page.locator('#ragTable tr').count(),4);
  assert.equal(await page.locator('#liveTable tr').count(),2);
  assert.match(await text('ragTable'),/60\.656 ms.*62\.186 ms.*35\/96/);
  assert.match(await text('liveTable'),/1816/);
  for (const [key,expected] of Object.entries({
    self:/403/, ok:/ID 保留/, reject:/不生成/, stale:/409/, swap:/槽位得 0/, retry:/过程证据得 0/
  })) {
    await pick('action',key);
    assert.match(await text('verdict'),expected);
  }
  assert.match(await text('delta'),/937 ms.*39.3%/);
  for (let i=0; i<8; i++) {
    await page.selectOption('#round',String(i));
    assert.ok(parseInt(await text('serialMs')) > parseInt(await text('parallelMs')));
    assert.doesNotMatch(await text('delta'),/P95/);
  }
  assert.equal(await text('parallelMs'),'1448 ms');
  assert.match(await text('load'),/6.00/);
  for (const value of ['', '0', '-5', '2.5', '100001']) {
    await page.fill('#orders',value);
    assert.match(await text('load'),/整数/);
  }
  await page.fill('#orders','360');
  await page.fill('#turns','2');
  assert.match(await text('load'),/12.00/);

  await pick('socket','close');
  assert.match(await text('wireSteps'),/Connection: close/);
  await pick('socket','reuse');
  assert.match(await text('wireFinding'),/中间代理/);
  await pick('socket','legacy');
  assert.match(await text('wireFinding'),/风险窗口/);
  assert.match(await text('naturalFinding'),/21806.*4 次失败/);
  assert.match(await text('perfRows'),/25.896/);
  await pick('group','1');
  assert.match(await text('perfRows'),/3105/);
  await pick('group','2');
  assert.match(await text('perfRows'),/3129/);
  assert.equal(await page.locator('#httpMinutes span').count(),60);
  await page.click('#httpFail');
  assert.match(await text('httpWindow'),/第 7 分钟.*失败 1 单/);
  await page.click('#httpWorst');
  assert.match(await text('httpWindow'),/第 51 分钟.*1329/);
  await pick('period','new');
  assert.equal(await page.locator('#httpMinutes span').count(),65);
  assert.ok(await page.isDisabled('#httpFail'));
  await page.click('#httpWorst');
  assert.match(await text('httpWindow'),/第 52 分钟.*2518/);
  await page.locator('#httpMinute').press('ArrowRight');
  assert.match(await text('httpWindow'),/第 53 分钟/);
  assert.match(await text('tailRows'),/555.408/);
  assert.match(await text('longDecision'),/通过.*93275/);

  const scripts = new Set();
  for (const topic of ['home','sla','noc','http']) {
    await pick('talk',topic);
    for (const mode of ['short','long','board']) {
      await pick('mode',mode);
      scripts.add(await text('speech'));
      const hint = page.locator('#response');
      assert.ok(!await hint.isVisible());
      await page.click('#hint summary');
      assert.ok(await hint.isVisible());
      assert.ok((await hint.innerText()).length>20);
    }
  }
  assert.equal(scripts.size,12);
  await page.locator('details').evaluateAll(ns => ns.forEach(n => n.open=true));
  await layout(page);
}

async function main() {
  const browser = await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try {
    const page = await browser.newPage({offline:true, reducedMotion:'reduce'});
    page.setDefaultTimeout(5000);
    const errors = [];
    page.on('pageerror',e => errors.push(e.message));
    page.on('request',r => {if(!r.url().startsWith('file:'))errors.push('network');});
    for (const width of [1366,390,320]) {
      await page.setViewportSize({width,height:870});
      await page.goto(pathToFileURL(path.join(docs,book)).href);
      await links(page);
      await practice(page);
      for (const file of ['guide','evaluation-business','evaluation-scenarios','evaluation-start']) {
        await page.goto(pathToFileURL(path.join(docs,file+'.html')).href);
        assert.ok(await page.locator('a[href="'+book+'"]').count());
        await layout(page);
      }
      console.log('PASS',width,'offline exercises, transport and twelve speeches, layout, links and four study entrances');
    }
    assert.deepEqual(errors,[]);
  } finally {
    await browser.close();
  }
}
main().catch(e => {console.error(e); process.exitCode=1;});
