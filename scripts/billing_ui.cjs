// Run after a completed synthetic batch on the private pair. No writes to quotas or billing.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const env = process.env;
const root = env.CW_TEST_URL;
assert.ok(['http://127.0.0.1:8196','http://127.0.0.1:8197'].includes(root));
assert.equal(env.CW_SOAK,'isolated');
const path = '/admin/governance/tails';

(async () => {
  const browser = await chromium.launch({executablePath:env.CW_CHROME, headless:true});
  try {
    const page = await browser.newPage();
    const errors = [];
    page.setDefaultTimeout(14000);
    page.on('pageerror',e => errors.push(e.name));
    const read = token => page.request.get(root+path,{
      maxRedirects:0, headers:token ? {Authorization:'Bearer '+token} : {}
    });
    assert.equal((await read()).status(),401);
    assert.equal((await read(env.CW_USER_TOKEN)).status(),403);
    const second = await read(env.CW_SECOND_TOKEN);
    assert.equal(second.status(),200);
    const other = await second.json();
    await page.goto(root);
    await page.fill('#token',env.CW_ADMIN_TOKEN);
    await page.click('#login button');
    await page.click('nav [data-go=governance]');
    await page.waitForSelector('#opsMetrics h2');
    const response = page.waitForResponse(r => r.url() === root + path);
    await page.click('#opsSlowLoad');
    const r = await response;
    assert.equal(r.status(),200);
    const rows = await r.json();
    assert.equal(rows.length,20);
    const table = page.locator('#opsSlow tbody tr');
    await table.first().waitFor();
    assert.equal(await table.count(),rows.length);
    for (const [i,row] of rows.entries()) {
      assert.ok(!other.some(b => b.id === row.id));
      assert.ok(!Object.keys(row).some(k => /token|prompt|user|account|answer|output/i.test(k)));
      assert.ok(['reserve','settle'].includes(row.peak_phase));
      assert.ok(row.peak_lock_us >= 0 && row.peak_server_us >= row.peak_lock_us);
      const cells = await table.nth(i).locator('td').allTextContents();
      assert.equal(cells[0],row.id);
      assert.equal(cells[3],row.peak_phase === 'reserve' ? '预留' : '结算');
      const format = us => us == null ? '—' : (us/1000).toFixed(3);
      assert.deepEqual(cells.slice(4),[row.billing_us,row.peak_lock_us,row.peak_server_us,
        row.peak_finish_us,row.acquire_us].map(format));
    }
    for (const width of [1366,390,320]) {
      await page.setViewportSize({width,height:880});
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth<=innerWidth+1),
        'overflow '+width);
    }
    assert.deepEqual(errors,[]);
    console.log('PASS tails 401/403, project separation, 20 paired samples, ms formatting, 1366/390/320');
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e.name,e.message.split('\n')[0].slice(0,95));process.exitCode=1;});
