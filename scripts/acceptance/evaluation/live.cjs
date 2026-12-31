// Disposable loopback lab only. Start scripts/model_fixture.py; map provider lab to it.
// Requires CW_SOAK=isolated, CW_TEST_URL, CW_ADMIN_TOKEN, CW_USER_TOKEN,
// CW_SECOND_TOKEN, CW_CHROME, Python and Node Playwright. Never accepts arbitrary model keys.
'use strict';
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { spawnSync } = require('node:child_process');
const { readFile } = require('node:fs/promises');
const { resolve } = require('node:path');
const { chromium } = require('playwright');

const base = process.env.CW_TEST_URL;
const root = base + '/admin/evaluations';
const tag = randomUUID().slice(0, 8);
const step = {name: 'fixture'};

function prepare() {
  assert.equal(process.env.CW_SOAK, 'isolated');
  assert.match(base, /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/);
  // Reuse the fixture deployment helpers and keep the bearer out of argv and logs.
  const result = spawnSync('python', ['-B', '-c', [
    'from evaluation_check import local_environment',
    'local_environment()',
    'from resilience_check import app, model',
    'ref = model("ok")',
    'print(app("web-target", ref, None), app("web-referee", ref, None))',
  ].join('\n')], {cwd:resolve(__dirname, '../..'), encoding:'utf8', timeout:60000});
  assert.equal(result.status, 0, 'Local agent preparation failed');
  assert.match(result.stdout.trim(), /^web-target-[a-f0-9]+ web-referee-[a-f0-9]+$/);
  return result.stdout.trim().split(' ');
}

async function login(browser, token, errors) {
  const page = await browser.newPage({viewport:{width:1366,height:920}, serviceWorkers:'block'});
  page.on('pageerror', () => errors.push('pageerror'));
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    return url.origin === base ? route.continue() : route.abort();
  });
  page.setDefaultTimeout(25000);
  await page.goto(base);
  await page.locator('#token').fill(token);
  await page.click('#login button');
  await page.locator('#home').waitFor();
  return page;
}

async function download(page, selector) {
  const pending = page.waitForEvent('download');
  await page.click(selector);
  return JSON.parse(await readFile(await (await pending).path(), 'utf8'));
}

async function post(page, path, selector) {
  const pending = page.waitForResponse(r => r.url() === root + path && r.request().method() === 'POST');
  await page.click(selector);
  const response = await pending;
  assert.equal(response.status(), 200);
  return response.json();
}

async function run() {
  const [target, judge] = prepare();
  const browser = await chromium.launch({executablePath:process.env.CW_CHROME, headless:true});
  const errors = [];
  try {
    step.name = 'roles';
    const viewer = await login(browser, process.env.CW_USER_TOKEN, errors);
    assert.equal(await viewer.locator('[data-go=evaluations]').isVisible(), false);
    await viewer.close();
    const page = await login(browser, process.env.CW_ADMIN_TOKEN, errors);
    const by = id => page.locator('#' + id);
    step.name = 'suite';
    await page.click('[data-go=evaluations]');
    await by('evNew').click();
    await by('evKey').fill('web-live-' + tag);
    await by('evName').fill('专线工单 · 本机模拟');
    await by('evId').fill('ticket');
    await by('evMessage').fill('合成专线故障工单已受理。请返回受理状态码。');
    await by('evExpected').fill('OK');
    await by('evForbidden').fill('已完工');
    const suite = await post(page, '/suites', '#evSave');
    assert.equal(suite.revision, 1);
    assert.deepEqual(suite.questions[0].expected, ['OK']);

    step.name = 'consent';
    await by('evMode').selectOption('LIVE');
    await by('evAgent').selectOption(target);
    await by('evConsent').check();
    await by('evJudge').selectOption(judge);
    assert.equal(await by('evConsent').isChecked(), false);
    let writes = 0;
    page.on('request', r => {
      if(r.url() === root + '/jobs' && r.method() === 'POST') writes++;
    });
    await by('evSubmit').click();
    assert.equal(await by('evConsent').evaluate(el => el.validity.valueMissing), true);
    assert.equal(writes, 0);
    await by('evConsent').check();
    step.name = 'LIVE';
    const live = await post(page, '/jobs', '#evSubmit');
    assert.equal(live.agentKey, target);
    assert.equal(live.judgeKey, judge);
    assert.equal(live.mode, 'LIVE');
    assert.equal(live.suiteId, suite.id);
    await by('evReport').getByText('验收通过', {exact:true}).waitFor();
    await page.click('#evRaw summary >> nth=0');
    assert.match(await by('evEvidence').innerText(), /在线轨迹不留存回答正文/);
    const summary = await download(page, '#evDownload');
    assert.equal(summary.job.id, live.id);
    assert.equal(summary.job.status, 'COMPLETED');
    assert.equal(summary.report.completed, 1);
    assert.ok(summary.report.passed && summary.report.tokens > 0);
    assert.equal(summary.report.metrics.find(m => m.key === 'judge').score, .8);
    assert.deepEqual(Object.keys(summary).sort(), ['job', 'report']);

    step.name = 'external';
    await by('evRetest').click();
    await by('evMode').selectOption('EXTERNAL');
    const manifest = await download(page, '#evManifest');
    assert.equal(manifest.suiteId, suite.id);
    assert.deepEqual(Object.keys(manifest.cases[0]).sort(), ['id','inputs','message']);
    const file = {suiteId:suite.id, external:{alias:'web-fixture',revision:'v1',adapter:'HTTP_JSON',
      tokensKnown:false,costKnown:false}, traces:[{id:'ticket',answer:'已完工',status:'completed',
      abstained:false,tokens:0,costNano:0,latencyMs:10}]};
    await by('evCaptureFile').setInputFiles({name:'fixture.json', mimeType:'application/json',
      buffer:Buffer.from(JSON.stringify(file))});
    await page.waitForFunction(() => document.querySelector('#evCapture').value.includes('web-fixture'));
    const replay = await post(page, '/jobs', '#evSubmit');
    assert.equal(replay.mode, 'REPLAY');
    assert.equal(replay.external.alias, file.external.alias);
    await by('evReport').getByText('未通过验收', {exact:true}).waitFor();
    assert.match(await by('evReport').innerText(), /计量不全/);
    assert.equal(writes, 2);
    await page.setViewportSize({width:390,height:844});
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth+2));
    assert.deepEqual(errors, []);
    console.log('PASS viewer hidden, suite, consent reset, LIVE target + judge, download, blind manifest, external fail and mobile');
  } finally {
    await browser.close();
  }
}

run().catch(error => {
  console.error('FAIL', step.name, error.name, error.stack?.match(/live\.cjs:\d+/g));
  process.exitCode = 1;
});
