// Loopback only. Never print a credential, browser trace, response body or DOM snapshot.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const base = 'http://127.0.0.1:8186';
const id = 'access-' + Date.now().toString(36);
const errors = [];
async function open(browser, token) {
  const p = await browser.newPage({viewport:{width:1400,height:920}});
  p.on('dialog',d=>d.accept());
  p.on('pageerror',e=>errors.push(e.name));
  p.setDefaultTimeout(10000);
  await p.goto(base);
  await p.fill('#token',token);
  await p.click('#login button');
  await p.waitForSelector('#home');
  return p;
}
async function mobile(p) {
  await p.setViewportSize({width:390,height:844});
  assert.equal(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),true);
}
async function check(browser) {
  const p = await open(browser,process.env.CW_ADMIN_TOKEN);
  const app = await p.locator('#cards .card small').first().textContent();
  const appKey = app.split('/').pop().trim();
  await p.click('#accessNav');
  await p.click('#newMember');
  await p.fill('#memberKey',id);
  await p.selectOption('#channel','ENTERPRISE');
  assert.ok(await p.isVisible('#clientId'));
  await p.selectOption('#channel','KEY');
  await p.selectOption('#memberRole','DEVELOPER');
  await p.fill('#grantApps',appKey);
  await p.check('#delegable');
  await p.click('#saveMember');
  await p.waitForSelector('#rotation');
  await p.click('#rotate');
  await p.waitForSelector('#issuedBox');
  const secret = await p.inputValue('#issued');
  assert.ok(secret.startsWith('cw8_m_'));
  await p.click('#forgetSecret');
  assert.equal(await p.inputValue('#issued'),'');
  await mobile(p);
  const dev = await open(browser,secret);
  await dev.getByText('修改草稿',{exact:true}).click();
  await dev.waitForSelector('#devForm');
  assert.ok(!await dev.isVisible('nav [data-go="models"]'));
  await dev.click('#accessNav');
  await dev.waitForSelector('#delegateForm');
  assert.ok(!await dev.isVisible('#ownerPanel'));
  await dev.click('#issueGrant');
  await dev.waitForSelector('#issuedBox');
  const delegated = await dev.inputValue('#issued');
  assert.ok(delegated.startsWith('cw8_d_'));
  assert.equal(await dev.evaluate(()=>localStorage.length+sessionStorage.length),0);
  await mobile(dev);
  const child = await open(browser,delegated);
  assert.ok(!await child.isVisible('#accessNav'));
  assert.equal(await child.locator('#cards .card').count(),1);
  await dev.click('#grantList button');
  await dev.waitForSelector('#grantList button',{state:'hidden'});
  const status = async key => (await p.request.get(base+'/v1/me',{headers:{Authorization:'Bearer '+key}})).status();
  assert.equal(await status(delegated),401);
  await p.click('#revokeMember');
  await p.waitForSelector('#revokeMember',{state:'hidden'});
  assert.equal(await status(secret),401);
  assert.ok((await p.textContent('#accessAudit')).includes(id));
  assert.deepEqual(errors,[]);
  console.log('PASS owner issue/clear/disable/audit, developer draft and delegate, child recall, no browser storage, 390px');
}
(async()=>{
  const browser = await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try { await check(browser); }
  catch (e) { console.error(e.name,e.stack.split('\n').filter(s=>s.includes('access_ui_check.cjs')).join(' ')); process.exitCode=1; }
  finally { await browser.close(); }
})();
