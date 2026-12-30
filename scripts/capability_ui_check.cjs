// Disposable loopback environment. Browser errors report locations only, never credentials.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const base = 'http://127.0.0.1:8186';
const id = 'cap-'+Date.now().toString(36);
const errors = [];
async function request(path, method = 'GET', data) {
  const res = await fetch(base+path,{method, headers:{Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN,
    'Content-Type':'application/json'}, body:JSON.stringify(data)});
  assert.equal(res.status,200,path);
  return res.json();
}
async function open(browser, token) {
  const p=await browser.newPage({viewport:{width:1380,height:910}});
  p.setDefaultTimeout(15000);
  p.on('dialog',d=>d.accept());
  p.on('pageerror',e=>errors.push(e.name));
  await p.goto(base);
  await p.fill('#token',token);
  await p.click('#login button');
  await p.click('nav [data-go=capabilities]');
  await p.waitForSelector('#capabilities');
  return p;
}
async function fits(p) {
  assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
}
async function check(browser) {
  const member='/admin/access/members/'+id;
  await request(member,'PUT',{expectedVersion:0, profile:{channel:'KEY',role:'ADMIN',enabled:true,
    delegable:false,maxInFlight:2,rights:{agents:[],documents:[],objects:[]}}});
  const secret=(await request(member+'/rotate','POST',{expectedVersion:1,days:1})).token;
  const admin=await open(browser,secret);
  await admin.click('#discover');
  await admin.waitForSelector('#foundTools .row');
  await admin.click('#nextTools');
  await admin.getByText('共 23 项 · 第 2 页').waitFor();
  await admin.locator('#foundTools button').first().click();
  const alias=(await admin.textContent('#proposalTitle')).split(' · ')[0];
  await admin.fill('#toolPurpose','查询模拟工单状态');
  await admin.fill('#toolExclusion','修改工单');
  await admin.fill('#toolExample','WO-21');
  await admin.check('#reconnect');
  await admin.click('#propose');
  await admin.locator('#registrations .review-item').filter({hasText:alias+' · 待审核'}).waitFor();
  assert.equal(await admin.locator('#registrations button').count(),0);
  const p=await open(browser,process.env.CW_ADMIN_TOKEN);
  const review=p.locator('#registrations .review-item').filter({hasText:alias+' · '});
  await review.locator('input').fill('已复核参数与只读范围');
  await review.getByText('批准',{exact:true}).click();
  await review.getByText(/已批准/).waitFor();
  await p.click('#skillsTab');
  await p.fill('#skillKey',id);
  await p.fill('#skillName','工单步骤');
  await p.fill('#skillSummary','查询工单进度');
  await p.fill('#skillAgents',id);
  await p.fill('#skillBody','先核对本轮工单标识 SKILL_MARK');
  await p.selectOption('#skillLoading','ON_DEMAND');
  await p.check('#skillSearch');
  await p.check('#skillTools input[value="'+alias+'"]');
  await p.click('#publishSkill');
  await p.locator('#skillStatus').filter({hasText:id+'@1'}).waitFor();
  await p.fill('#skillSummary','复核工单进度');
  await p.click('#publishSkill');
  await p.locator('#skillStatus').filter({hasText:id+'@2'}).waitFor();
  await p.locator('#skillVersions details').filter({hasText:'摘要'}).waitFor();
  const pending=p.waitForEvent('download');
  await p.click('#exportSkill');
  const file=await pending;
  await p.click('#newSkill');
  await p.setInputFiles('#skillFile',await file.path());
  await p.waitForFunction(()=>document.getElementById('skillBody').value.includes('SKILL_MARK'));
  assert.equal(await p.inputValue('#skillKey'),'');
  await p.setViewportSize({width:390,height:844});
  await fits(p);
  await p.click('#mcpTab');
  await fits(p);
  await p.click('#toggleNav');
  await p.click('nav [data-go=edit]');
  await p.fill('#key',id);
  await p.fill('#name','工单助手 '+id);
  await p.fill('#instructions','按实际查询结果答复');
  await p.selectOption('#mode','AGENT');
  const model=await p.locator('#modelRef option').evaluateAll(nodes=>nodes.find(n=>n.value.startsWith('no-tool-'))?.value);
  assert.ok(model,'run capability_check.py first');
  await p.selectOption('#modelRef',model);
  await p.click('#expandAll');
  await p.selectOption('#skillRef',id+'@1');
  assert.ok(await p.isDisabled('#skill'));
  await p.check('.toolEnabled[value="'+alias+'"]');
  await p.check('.toolRequired[value="'+alias+'"]');
  await p.fill('#inputNames','workOrderId');
  await p.fill('#toolCalls','3');
  await p.click('button[form=settings][value=publish]');
  await p.waitForSelector('#home');
  assert.equal((await request('/admin/agents/'+id)).spec.skillRef,id+'@1');
  await p.click('#toggleNav');
  await p.click('nav [data-go=capabilities]');
  await p.click('#skillsTab');
  await p.getByRole('button',{name:id+'@2',exact:true}).click();
  await p.click('#retireSkill');
  await p.locator('#skillList').getByText(id+'@3 · 已注销').waitFor();
  await p.click('#mcpTab');
  await review.locator('input').fill('验证结束');
  await review.getByText('永久注销',{exact:true}).click();
  await review.getByText(/已注销/).waitFor();
  assert.deepEqual(errors,[]);
  console.log('PASS Chrome two-person approval, pagination, skill publish/export/import, bind on mobile, retire and revoke');
}
(async()=>{
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try { await check(browser); }
  catch(e) { console.error(e.name,e.stack.split('\n').filter(s=>s.includes('capability_ui_check.cjs')).join(' ')); process.exitCode=1; }
  finally { await browser.close(); }
})();
