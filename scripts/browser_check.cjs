// Only run against a fresh test project. Changes the "assistant" application and "manual" KB.
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const base = 'http://127.0.0.1:8186';
const {CW_ADMIN_TOKEN, CW_USER_TOKEN, CW_CHROME} = process.env;
async function test(browser) {
  const page = await browser.newPage({viewport:{width:1300,height:870}});
  const errors = [];
  page.on('pageerror', err => errors.push(err.name));
  page.setDefaultTimeout(20000);
  page.on('dialog', dialog => dialog.accept());
  const visible = id => page.waitForSelector(id,{state:'visible'});
  const fits = async () => assert.ok(await page.evaluate(() =>
    document.documentElement.scrollWidth <= window.innerWidth
  ),'Unexpected horizontal overflow');
  async function login(path,token) {
    await page.goto(base+path);
    await page.fill('#token',token);
    await page.click('#login button');
    await visible(page.viewportSize().width < 768 ? '#toggleNav' : '#nav');
    assert.equal(await page.inputValue('#token'),'');
  }
  const click = id => page.click(id);
  const fill = (id,value) => page.fill('#'+id,value);
  try {
    await login('/',CW_ADMIN_TOKEN);
    await click('nav [data-go=kb]');
    await fill('kbKey','manual');
    await fill('docKey','handbook');
    await fill('docTitle','青禾操作规范');
    await fill('docText','模拟业务规定，青禾宽带工单的升级代号为 QH73。');
    await click('#ingest button');
    await page.waitForSelector('#indexed:text("1 个片段")');
    await fill('query','青禾升级代号');
    await click('#retrieve button');
    await visible('#hits p:text("QH73")');
    await fits();
    console.log('PASS document ingest + hybrid search');
    await click('nav [data-go=edit]');
    await visible('#edit');
    const existing = page.locator('#drafts button').filter({hasText:'· assistant'});
    if (await existing.count()) {
      await existing.click();
      await page.waitForFunction(() => document.querySelector('#key').value === 'assistant');
    } else await fill('key','assistant');
    await fill('name','青禾宽带助手');
    await click('#expandAll');
    await fill('description','按业务手册查询升级代号，并查看回答出处。');
    await page.selectOption('#mode','RAG');
    await fill('knowledgeBase','manual');
    await fill('instructions','简短回答。缺少依据时拒答。');
    await fits();
    const publish = async () => {
      await click('button[form=settings][value=publish]');
      await visible('#home');
    };
    await publish();
    console.log("PASS publish");
    const card = page.locator('.card').filter({hasText:'青禾宽带助手'});
    await card.getByText('编辑').click();
    await visible('#history strong');
    await fill('name','青禾宽带助手二版');
    await publish();
    console.log("PASS publish");
    await visible('.card h3:text("青禾宽带助手二版")');
    await card.getByText('编辑').click();
    await click('#history button');
    await visible('#notice:text("已切换线上版本")');
    await click('nav [data-go=home]');
    await visible('.card h3:text-is("青禾宽带助手")');
    console.log('PASS two live versions + rollback');
    await click('#logout');
    await visible('#entry');
    await page.setViewportSize({width:390,height:844});
    await fits();
    await login('/apps/assistant',CW_USER_TOKEN);
    await visible('#chat');
    assert.equal(await page.locator('.admin:visible').count(),0);
    assert.equal(await page.textContent('#agent'),'青禾宽带助手');
    await fill('message','青禾宽带工单的升级代号是什么？');
    await click('#send');
    await page.waitForSelector('#progress:text("completed")',{timeout:95000});
    assert.match(await page.textContent('.bubble:not(.mine)'),/QH73/);
    await fits();
    await click('.bubble button');
    await visible('#source[open]');
    assert.match(await page.textContent('#excerpt'),/QH73/);
    await fits();
    await click('#source button');
    await click('#fresh');
    assert.equal(await page.locator('.bubble').count(),0);
    assert.deepEqual(errors,[]);
    console.log('PASS direct mobile link + staff scope + real answer + citation + new conversation');
  } catch(err) {
    console.error('FAIL',err.name,(await page.locator('main section:visible').first().getAttribute('id')),
      (await page.textContent('#notice')).slice(0,100), (await page.textContent('#progress')).slice(0,20));
    throw err;
  }
}
(async () => {
  const browser = await chromium.launch({executablePath:CW_CHROME,headless:true});
  try {await test(browser);} finally {await browser.close();}
})().catch(err => {
  const safe = String(err.message).split('Call log:')[0];
  console.error([CW_ADMIN_TOKEN,CW_USER_TOKEN].filter(Boolean).reduce((msg,key) => msg.replaceAll(key,'***'),safe));
  process.exitCode = 1;
});
