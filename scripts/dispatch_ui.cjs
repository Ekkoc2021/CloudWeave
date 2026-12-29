'use strict';

// Browser-only checks for a disposable local fixture. Seed WO-AUDIT-1 (MANUAL),
// then WO-AUDIT-2 .. WO-AUDIT-101 (COMPENSATED) with later approval times.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const {CW_TEST_URL: origin, CW_ADMIN_TOKEN: owner, CW_CHROME: chrome, CW_SOAK} = process.env;
if (CW_SOAK !== 'isolated' || !/^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(origin) || !owner) {
  throw new Error('Set isolated mode, loopback test URL and owner fixture token');
}

(async () => {
  const browser = await chromium.launch({headless:true,executablePath:chrome});
  try {
    const page = await browser.newPage({viewport:{width:1366,height:860},serviceWorkers:'block'});
    page.setDefaultTimeout(10000);
    const faults = [];
    page.on('pageerror', error => faults.push(error.name));
    await page.route('**/*', route => {
      const request = route.request();
      if (request.method() !== 'GET' || new URL(request.url()).origin !== origin) {
        faults.push('Unexpected write or external request');
        return route.abort();
      }
      return route.continue();
    });
    await page.goto(origin);
    await page.fill('#token',owner);
    await page.click('#login button');
    await page.click('#nav [data-go="business"]');
    const list = page.locator('#dispatchList');
    const cards = list.locator('article');
    const button = label => list.getByRole('button',{name:label,exact:true}).first();
    const manual = cards.filter({hasText:/WO-AUDIT-1 · /});
    const fits = async () => assert.ok(await list.evaluate(node =>
      node.scrollWidth <= node.clientWidth + 1 && node.getBoundingClientRect().right <= innerWidth + 1
    ),'Ledger exceeds viewport');
    await cards.first().waitFor();
    assert.equal(await cards.count(),25);
    assert.equal(await manual.count(),0);
    assert.ok(await button('上一页').isDisabled());
    await fits();
    await button('查看待办').click();
    await manual.waitFor();
    assert.equal(await page.inputValue('#dispatchState'),'MANUAL');
    assert.match(await manual.locator('h3').innerText(),/待人工核对/);
    await manual.getByRole('button',{name:'操作记录'}).click();
    await manual.getByRole('button',{name:'收起记录'}).waitFor();
    await manual.getByRole('button',{name:'再次查证'}).click();
    await manual.locator('textarea').fill('本地演练，仅检查表单，取消提交');
    await manual.getByRole('button',{name:'取消'}).click();
    assert.ok(await manual.locator('textarea').isHidden());
    await page.setViewportSize({width:390,height:844});
    await fits();
    await page.selectOption('#dispatchState','');
    const seen = new Set();
    let pages = 0;
    for (;;) {
      await cards.first().waitFor();
      assert.ok(++pages <= 20,'Unexpected volume or cursor loop in fixture');
      for (const heading of await cards.locator('h3').allTextContents()) {
        const id = /^WO-AUDIT-(\d+) · /.exec(heading)?.[1];
        if (!id) continue;
        assert.ok(!seen.has(id),'Duplicate ticket across adjacent pages');
        seen.add(id);
      }
      if (await button('下一页').isDisabled()) break;
      await button('下一页').click();
    }
    assert.ok(pages >= 5);
    for (let i=1;i<=101;i++) assert.ok(seen.has(String(i)),'Missing synthetic ticket '+i);
    await button('上一页').click();
    await cards.first().waitFor();
    assert.ok(await button('下一页').isEnabled());
    await fits();
    assert.deepEqual(faults,[]);
    console.log('PASS ledger pending filter, history, cancel, desktop/mobile layout, pages='+pages+', unique tickets='+seen.size);
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error(String(error.message).split('\n')[0].replaceAll(owner,'[redacted]'));
  process.exitCode = 1;
});
