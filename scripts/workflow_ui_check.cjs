'use strict';
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const env=process.env;
const key=env.WF_TEST;

(async()=>{
  const browser=await chromium.launch({executablePath:env.CW_CHROME,headless:true});
  const errors=[];
  async function login(token) {
    const page=await browser.newPage({viewport:{width:1366,height:960}});
    page.on('pageerror',e=>errors.push(e.name));
    page.setDefaultTimeout(17500);
    await page.goto('http://127.0.0.1:8186');
    await page.fill('#token',token);
    await page.click('#login button');
    await page.click('#flowsNav');
    await page.waitForSelector('#flowOpen');
    return page;
  }
  const p=await login(env.CW_ADMIN_TOKEN);
  async function fits() {
    assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  }
  try {
    await p.click('#flowDesign');
    await p.click('#flowSample');
    await fits();
    const node=id=>p.locator('[data-node="'+id+'"]');
    const prop=k=>p.locator('#flowInspector [data-prop="'+k+'"]');
    assert.equal(await p.locator('.wfNode').count(),5);
    await p.fill('#flowKey',key);
    const handle=node('n1').locator('.wfDrag');
    const pos=await handle.boundingBox();
    await p.mouse.move(pos.x+18,pos.y+6);
    await p.mouse.down();
    await p.mouse.move(pos.x+34,pos.y+42,{steps:6});
    await p.mouse.up();
    assert.ok((await handle.boundingBox()).y>pos.y+22);
    await node('n1').locator('button').first().click();
    await node('n2').locator('b').click();
    await prop('agent').nth(0).selectOption(env.WF_LINE);
    await prop('agent').nth(1).selectOption(env.WF_DEVICE);
    await prop('task').first().fill('WF13:A');
    await prop('task').last().fill('WF13:B');
    await node('n5').locator('b').click();
    await prop('agent').selectOption(env.WF_LINE);
    await p.click('#flowSave');
    await p.waitForFunction(ref=>document.getElementById('flowVersions').value===ref,key+'@1');
    assert.ok(await node('n1').evaluate(n=>n.offsetTop>50));
    assert.equal(await p.locator('#flowBoard path').count(),4);
    await p.setViewportSize({width:390,height:844});
    await fits();
    await p.click('#flowTimer');
    await p.selectOption('#flowScheduled',key+'@1');
    await p.fill('#flowJob',key);
    await p.fill('#flowScheduledMessage','check');
    await p.click('#flowCron button');
    p.on('dialog',d=>d.accept());
    await p.locator('#flowScheduleList .row').filter({hasText:key}).locator('button').click();
    await p.locator('#flowScheduleList .row').filter({hasText:key}).filter({hasText:'已停用'}).waitFor();
    await fits();
    await p.click('#flowOpen');
    await p.selectOption('#flowSelect',key+'@1');
    await p.fill('#flowMessage','专线检查');
    await p.click('#flowStart button');
    await p.locator('#flowResult h3').filter({hasText:'待审批'}).waitFor();
    assert.match(await p.textContent('#flowResult .wfOut'),/LINE-101[\s\S]+DEVICE-202/);
    await fits();
    const reviewer=await login(env.WF_REVIEW);
    assert.ok(await reviewer.isHidden('#flowTimer'));
    await reviewer.click('#flowReview');
    const review=reviewer.locator('#flowInbox article').filter({hasText:key+'@1'});
    await review.locator('textarea').fill('人工核对完毕');
    await review.locator('button.primary').click();
    await p.locator('#flowResult button.primary').click();
    await p.locator('#flowResult h3').filter({hasText:'完成'}).waitFor();
    assert.match(await p.textContent('#flowResult .wfOut'),/人工核对完毕/);
    await fits();
    assert.deepEqual(errors,[]);
    console.log('PASS Chrome desktop/mobile drag, wire, version pins, schedule save/disable, peer approve, resume');
  } catch(e) {
    console.error('Last browser message:',await p.textContent('#notice'));
    throw e;
  } finally {await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
