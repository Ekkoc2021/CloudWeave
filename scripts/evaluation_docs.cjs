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
  assert.equal(operations.length, 8);
  assert.equal(Object.keys(api.components.schemas).length, 18);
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
  console.log('PASS 8 operations, 18 schemas, 11 synthetic batches and observed latency, tokens, cost');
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
      if (!request.url().startsWith('file:')) problems.push('Network access');
    });
    for (const phase of [31, 32, 33]) await inspect(page, phase);
    assert.deepEqual(problems, []);
  } finally {
    await browser.close();
  }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
