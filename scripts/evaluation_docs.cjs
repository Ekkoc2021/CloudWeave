// Offline check. Read the evidence committed alongside the lessons, never query a live project.
'use strict';
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { resolve } = require('node:path');
const { pathToFileURL } = require('node:url');
const docs = resolve(__dirname, '../docs');
const rounds = require('../docs/verification/32-benchmark.json').rounds;

function evidence() {
  const api = require('../docs/evaluation.openapi.json');
  const operations = Object.values(api.paths).flatMap(path => [path.get, path.post].filter(Boolean));
  assert.equal(operations.length, 17);
  assert.equal(Object.keys(api.components.schemas).length, 43);
  for (const [, name] of JSON.stringify(api).matchAll(/"\$ref":"#\/components\/schemas\/([^"]+)"/g))
    assert.ok(Object.hasOwn(api.components.schemas, name), name);

  const cohort = require('../docs/verification/33-observations.json');
  assert.equal(cohort.synthetic, true);
  assert.equal(cohort.batches.length, 11);
  for (const batch of cohort.batches) {
    if (batch.status === 'CANCELLED') {
      assert.equal(batch.done, 0);
      continue;
    }
    const rows = batch.observations;
    assert.equal(batch.status, 'COMPLETED');
    assert.equal(batch.done, batch.total);
    assert.equal(rows.length, batch.total);
    const sorted = rows.map(row => row[0]).sort((a, b) => a - b);
    for (const q of [50, 95, 99])
      assert.equal(batch['p' + q + 'Ms'], sorted[Math.ceil(q * rows.length / 100) - 1], batch.case);
    for (const i of [1, 2])
      assert.equal(batch[cohort.columns[i]], rows.reduce((sum, row) => sum + row[i], 0), batch.case);
  }
  console.log('PASS 17 operations, 43 schemas, 11 synthetic batches and observed latency, tokens, cost');
}

async function inspect(page, phase) {
  const name = 'evaluation-' + phase + '.html';
  await page.goto(pathToFileURL(resolve(docs, name)).href);
  const find = selector => page.locator(selector);
  const text = selector => find(selector).innerText();
  const ids = await find('[id]').evaluateAll(nodes => nodes.map(node => node.id));
  assert.equal(new Set(ids).size, ids.length);
  const links = await find('a[href]').evaluateAll(nodes => nodes.map(node => node.getAttribute('href')));
  for (const href of links) {
    const [file, hash] = href.split('#');
    if (file) {
      const target = resolve(docs, file);
      assert.ok(fs.statSync(target).isFile(), href);
      if (hash) assert.ok(fs.readFileSync(target, 'utf8').includes('id="' + hash + '"'), href);
    } else assert.ok(ids.includes(hash), href);
  }
  const slide = (selector, value) => find(selector).evaluate((input, n) => {
    input.value = n;
    input.dispatchEvent(new Event('input', {bubbles:true}));
  }, value);
  if (phase === 31) {
    for (let i = 0; i < 3; i++) {
      await find('[data-case="' + i + '"]').click();
      assert.ok((await text('#summary')).includes('任务 ' + (i + 1) + '/3'));
    }
    assert.match(await text('#weighted'), /0\.900/);
    await slide('#prob', 0);
    assert.match(await text('#weighted'), /0\.600/);
  } else if (phase === 32) {
    assert.deepEqual(JSON.parse(await find('#timings').textContent()), rounds);
    for (const [key, n, output] of [['rank',5,'#rankMath'],['cause',3,'#fLayer'],['gate',4,'#gResult']]) {
      const buttons = find('[data-' + key + ']');
      assert.equal(await buttons.count(), n);
      const outcomes = new Set();
      for (const button of await buttons.all()) {
        await button.click();
        assert.equal(await button.getAttribute('aria-pressed'), 'true');
        outcomes.add(await text(output));
      }
      assert.ok(outcomes.size > 1, output);
    }
    assert.equal(rounds.length, 24);
    for (const [i, row] of rounds.entries()) {
      await slide('#round', i + 1);
      assert.ok((await text('#timeMath')).includes((row.elapsedNs.C / 768000).toFixed(2)));
    }
  } else if (phase === 34) {
    await find('#origin').selectOption({index:1});
    assert.match(await text('#answer'),/缺测/);
    await find('#observed').check();
    assert.match(await text('#answer'),/顺序/);
    await find('#origin').selectOption({index:2});
    assert.match(await text('#answer'),/评审/);
  } else if (phase === 35) {
    const before = await text('#memoryScores');
    await find('#memoryOptions [data-mode="stale"]').click();
    assert.notEqual(await text('#memoryScores'),before);
  } else if (phase === 36) {
    const results = new Set();
    for (const btn of await find('button[data-case]').all()) {
      await btn.click();
      results.add(await text('#verdict'));
    }
    assert.ok(results.size >= 3);
  } else if (phase === 37) {
    const before = await text('#judgeResult');
    await slide('#repeat',5);
    assert.notEqual(await text('#judgeResult'),before);
  } else if (phase === 39) {
    assert.match(await text('#score'),/全部通过 1\/4/);
    await find('#strict').uncheck();
    assert.match(await text('#score'),/全部通过 4\/4/);
    await find('#strict').check();
  } else if (phase === 44) {
    await find('#rate').selectOption('50');
    assert.match(await text('#result'),/执行 2 批/);
    await slide('#limit',6);
    assert.match(await text('#result'),/执行 1 批/);
  } else if (phase === 47) {
    const runs=require('../docs/verification/47-pressure.json').runs;
    assert.deepEqual(JSON.parse(await find('#readings').textContent()),runs);
    await find('#approved').uncheck();
    assert.match(await text('#verdict47'),/阻断/);
    await find('#approved').check();
    assert.match(await text('#verdict47'),/通过/);
    await find('#load').selectOption('3');
    assert.ok((await text('#stats')).includes(String(runs[3].requests)));
  } else if (typeof phase==='number' && phase>=40) {
    assert.ok(await find('button,select,input').count()>0);
  } else if (phase === 'audit') {
    const rows = find('tbody tr');
    assert.equal(await rows.count(),39);
    assert.equal(new Set(await find('tbody tr td:first-child').allInnerTexts()).size,22);
    for (const [value,n] of [['有',18],['部分',12],['无',9],['本轮补齐',7]]) {
      await find('#state').selectOption(value);
      assert.equal(await find('tbody tr:visible').count(),n);
    }
    await find('#state').selectOption({index:0});
  } else if (phase === 38) {
    const sample = require('../docs/verification/38-balanced.json');
    const grades = require('../server/src/test/resources/evaluation/38-digits.json');
    assert.deepEqual(JSON.parse(await find('#observations').textContent()),sample);
    assert.deepEqual(JSON.parse(await find('#candidates').textContent()),grades);
    assert.equal(sample.batches.map(r=>r.arm).join(''),'ABC'+'BCA'+'CAB');
    for (const [i, arm] of [...'ABC'].entries()) {
      const runs=sample.batches.filter(x=>x.arm===arm);
      for (const r of runs) assert.equal(r.samples.reduce((v,x)=>v+x.tokens,0),r.tokens);
      const samples=runs.flatMap(r=>r.samples);
      const total=k=>samples.reduce((v,x)=>v+x[k],0);
      const ms=samples.map(x=>x.latencyMs).sort((a,b)=>a-b);
      const elapsed=runs.map(x=>x.elapsedMs).sort((a,b)=>a-b)[1];
      assert.deepEqual(await find('#rows tr').nth(i).locator('td').allInnerTexts(),
        [arm,total('task')+'/12',ms[5]+' / '+ms[11]+' ms',elapsed+' ms',String(total('tokens'))]);
    }
    assert.match(await text('#estimate'),/0\.211/);
    for (let i=0;i<3;i++) {
      await find('#round').selectOption({index:i+1});
      await find('#measure').selectOption({index:i});
      await find('#grade').selectOption({index:i});
      assert.match(await text('#rows'),/\/4/);
    }
  } else {
    const verdict = async passed => assert.match(await text('#verdict'), passed ? /^通过/ : /^拦截/);
    await verdict(false);
    await find('#approval').check();
    await verdict(true);
    for (const flag of ['#threshold','#matched']) {
      await find(flag).uncheck();
      await verdict(false);
      await find(flag).check();
    }
    await find('#mode').selectOption({index:1});
    await verdict(false);
  }
  for (const width of [1366, 390, 320]) {
    await page.setViewportSize({width, height:860});
    const full = await page.evaluate(() => document.documentElement.scrollWidth);
    assert.ok(full <= width + 1, name + ' width ' + width + ' overflow ' + full);
  }
  console.log('PASS', name, links.length, 'links, exercises, layout at 1366/390/320');
}

async function main() {
  evidence();
  const browser = await chromium.launch({executablePath:process.env.CW_CHROME, headless:true});
  try {
    const problems = [];
    const page = await browser.newPage({offline:true, reducedMotion:'reduce'});
    page.on('pageerror', error => problems.push(error.message));
    page.on('request', request => {
      if (!/^(file|data|blob):/.test(request.url())) problems.push('Network access');
    });
    for (const phase of [31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, "audit"]) await inspect(page, phase);
    assert.deepEqual(problems, []);
  } finally {
    await browser.close();
  }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
