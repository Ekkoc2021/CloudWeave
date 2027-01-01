// Isolated rehearsal only. Browser never sees a previously stored provider secret.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const env = process.env;
if (env.CW_SOAK !== 'isolated' || env.CW_FUNCTIONAL_ONLY !== '1' ||
    env.CW_TEST_URL !== 'http://127.0.0.1:58900' || env.CW_REHEARSAL_DB !== 'cw_schema_118a')
  throw Error('Run this only in the local capacity rehearsal');

(async () => {
  const browser = await chromium.launch({executablePath:env.CW_CHROME,headless:true});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(16000);
    await page.goto(env.CW_TEST_URL);
    await page.locator('#token').fill(env.CW_ADMIN_TOKEN);
    await page.locator('#login button').click();
    await page.locator('[data-go="models"]:visible').first().click();
    await page.locator('#poolPanel summary').click();
    await page.locator('#poolRead').click();
    await page.locator('#poolNew').waitFor();
    const rows = page.locator('#poolRows fieldset');
    assert.equal(await rows.count(),0);
    assert.match(await page.locator('#poolCaps').innerText(),/lab131/);
    const publish = async () => {
      const response = page.waitForResponse(r => r.url().endsWith('/capacity/pool') && r.request().method()==='PUT');
      await page.locator('#poolEditor button[type=submit]').click();
      const reply = await response;
      assert.equal(reply.status(),200);
      const data = await reply.json();
      assert(!/fixture-only|sealed|secret/.test(JSON.stringify(data)));
      await page.getByText('当前修订 '+data.revision,{exact:true}).waitFor();
      return data;
    };
    const initial = await page.locator('#poolPolicy').inputValue();
    await page.locator('#poolNew').click();
    await rows.locator('[name=id]').fill('browser-lab');
    await rows.locator('[name=secret]').fill('fixture-only');
    await page.locator('#poolPolicy').selectOption('WEIGHTED');
    assert.equal((await publish()).entries.length,1);
    assert.equal(await rows.locator('[name=secret]').inputValue(),'');
    await page.locator('#poolRead').click();
    await rows.locator('[name=secret]').waitFor();
    assert.equal(await rows.locator('[name=secret]').inputValue(),'');
    assert.equal(await page.locator('#poolPolicy').inputValue(),'WEIGHTED');
    await rows.locator('button').click();
    await page.locator('#poolPolicy').selectOption(initial);
    page.once('dialog', dialog => dialog.accept());
    assert.equal((await publish()).entries.length,0);
    console.log('PASS browser login, ownership, create, masked refresh, weighted policy, retirement and restore');
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error('Browser rehearsal failed',error.name, error.stack.split('\n').filter(s=>s.includes('model_capacity_ui.cjs:')).at(-1));
  process.exitCode=1;
});
