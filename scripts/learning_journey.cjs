'use strict';
// Destructive only in a disposable test project. See docs/verification/learning-practice.html.
// Both users operate the console in separate browser contexts. No direct API writes.
const assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto');
const {chromium}=require('playwright');
const {CW_TEST_URL:base,CW_ADMIN_TOKEN:owner,CW_REVIEW_TOKEN:review,CW_LAB_MODEL:model}=process.env;
delete process.env.CW_ADMIN_TOKEN;
delete process.env.CW_REVIEW_TOKEN;
const marker=randomUUID().slice(0,8);
const ticket='learn-ticket-'+marker, chat='learn-chat-'+marker;
const question='TICKET_CHECK_LEARN WO-21 处理到哪一步？几点恢复？';
const failures=[];
let phase='check isolation';

async function login(browser,token){
  const page=await browser.newPage({viewport:{width:1440,height:940},serviceWorkers:'block'});
  page.setDefaultTimeout(13000);
  page.on('pageerror',e=>failures.push(e.name));
  page.on('dialog',async d=>{
    if(!/提交工具|本次调用申请|替换当前|发布|替换已填写/.test(d.message())){
      failures.push('unexpected dialog');
      return d.dismiss();
    }
    await d.accept();
  });
  await page.route('**/*',route=>new URL(route.request().url()).origin===base
    ?route.continue():route.abort());
  await page.goto(base);
  await page.fill('#token',token);
  await page.click('#login button');
  await page.waitForSelector('#home');
  return page;
}

async function publish(p,id,tool){
  phase='wizard '+id;
  await p.click('#guideNew');
  await p.click(tool?'#gdModeAGENT':'#gdModeCHAT');
  await p.fill('#gdName',id);
  await p.fill('#gdKey',id);
  await p.fill('#gdPrompt',tool?'只根据工具回执说明状态。':'列出要核实的信息。');
  await p.click('#gdNext');
  if(tool){
    await p.check('#guided input[value=lookup_ticket]');
    await p.selectOption('#gdApproval','SINGLE');
    await p.fill('#guided input[data-field=workOrderId]','WO-21');
  }
  await p.selectOption('#gdModel',model);
  await p.click('#gdNext');
  await p.waitForSelector('#gdExpert');
  await p.click('#gdNext');
  await p.waitForSelector('#edit');
  await p.click('#fullView');
  if(tool){
    phase='draft save and return from review';
    await p.fill('#testMessage',question);
    const inputs=await p.inputValue('#testInputs');
    assert.equal(JSON.parse(inputs).workOrderId,'WO-21');
    await p.click('#edit button[form=settings]:not([value])');
    await p.locator('#revision').filter({hasText:'v2'}).waitFor();
    await p.waitForFunction(()=>!document.getElementById('settings').inert);
    await p.click('#fullView');
    await p.click('#editorReview');
    await p.click('#reviewReturnToEditor');
    await p.waitForSelector('#edit');
    assert.equal(await p.inputValue('#testMessage'),question);
    assert.equal(await p.inputValue('#testInputs'),inputs);
  }else{
    assert.ok(!(await p.inputValue('#testMessage')).includes('WO-21'));
  }
  phase='publish '+id;
  await p.click('#edit [value=publish]');
  const card=p.locator('#home .card').filter({has:p.getByRole('heading',{name:id,exact:true})});
  await card.waitFor();
  assert.equal((await card.innerText()).includes('每轮必调 1 项'),tool);
  return card;
}

async function decide(p,peer,allow){
  phase=allow?'approval':'rejection';
  await p.fill('#fields [data-param=workOrderId]','WO-21');
  await p.fill('#message',question);
  await p.click('#send');
  const notice=p.locator('#chatApproval');
  await notice.getByText('刷新审批状态').waitFor();
  const id=(await notice.innerText()).match(/申请 ([a-f\d-]{36})/i)?.[1];
  const release=(await notice.innerText()).match(/版本 ([a-f\d-]{36})/i)?.[1];
  assert.ok(id&&release);
  await p.setViewportSize({width:390,height:900});
  assert.ok(await notice.evaluate(n=>n.scrollWidth<=n.clientWidth+1));
  await p.setViewportSize({width:1440,height:940});
  await peer.locator('[data-go=reviews]:visible').first().click();
  await peer.click('#reviewTabs [data-tab=call]');
  const row=peer.locator('#reviewRows .approvalItem').filter({hasText:id});
  await row.waitFor();
  assert.ok((await row.innerText()).includes(release));
  assert.match(await row.innerText(),/lookup_ticket.*WO-21/);
  await row.getByLabel('审批意见').fill(allow?'合成单已核对':'拒绝演练，不得执行');
  const vote=peer.waitForResponse(r=>r.url().endsWith('/'+id+'/decisions')&&r.request().method()==='POST');
  await row.getByRole('button',{name:allow?'同意调用':'拒绝',exact:true}).click();
  assert.ok((await vote).ok());
  await notice.getByText('刷新审批状态').click();
  if(!allow){
    await notice.getByText(/已拒绝/).waitFor();
    assert.equal(await notice.getByText('执行已批准的请求').count(),0);
    return;
  }
  await notice.getByText('执行已批准的请求').click();
  await p.locator('#progress').filter({hasText:'completed'}).waitFor();
  await p.locator('#thread').getByText(/CW_PENDING_375/).waitFor();
  await p.locator('#thread').getByText(/工具已返回.*lookup_ticket/).first().waitFor({state:'attached'});
}

async function newSuite(p,key,message,expected,tool){
  phase='suite '+key;
  await p.click('[data-step=evSuite]');
  await p.click('#evNew');
  await p.fill('#evKey',key);
  await p.fill('#evName',key);
  await p.fill('#evMessage',message);
  await p.fill('#evExpected',expected);
  if(tool){
    await p.click('#evEditor details summary');
    await p.fill('#evInputs','{"workOrderId":"WO-21"}');
    await p.fill('#evTools','lookup_ticket');
  }
  await p.click('#evSave');
  await p.waitForSelector('#evTarget');
}

async function submitLive(p,id,status){
  phase='live '+id;
  await p.selectOption('#evMode','LIVE');
  await p.selectOption('#evAgent',id);
  await p.check('#evConsent');
  const posted=p.waitForResponse(r=>r.url().endsWith('/admin/evaluations/jobs')&&r.request().method()==='POST');
  await p.click('#evSubmit');
  const res=await posted;
  assert.equal(res.status(),status);
  return res.json();
}

async function evaluate(p){
  await p.click('[data-go=evaluations]');
  await newSuite(p,ticket,question,'CW_PENDING_375',true);
  const denial=await submitLive(p,ticket,403);
  assert.equal(denial.code,'TOOL_APPROVAL_UNSUPPORTED');
  await p.locator('#evHint').filter({hasText:/未创建评测任务.*第 1 题.*导入轨迹/}).waitFor();
  assert.equal(await p.isChecked('#evConsent'),false);
  assert.equal(await p.isVisible('#evAbandon'),false);
  assert.equal(await p.innerText('#evSubmit'),'提交评测');
  phase='synthetic replay';
  await p.selectOption('#evMode','REPLAY');
  await p.fill('#evJobName','单题合成回放 · 计量仅作演练');
  await p.click('#evTemplate');
  const rows=JSON.parse(await p.inputValue('#evTraces'));
  Object.assign(rows[0],{answer:'WO-21 正在处理中。回执 CW_PENDING_375。',tools:['lookup_ticket'],
    latencyMs:600,tokens:18,costNano:500000});
  await p.fill('#evTraces',JSON.stringify(rows));
  await p.click('#evSubmit');
  await p.locator('#evReport').getByText('验收通过',{exact:true}).waitFor();
  await newSuite(p,chat,'给出下一步核实建议','未达成的特定业务目标',false);
  const live=await submitLive(p,chat,200);
  assert.equal(live.mode,'LIVE');
  await p.locator('#evReport').getByText('未通过验收',{exact:true}).waitFor();
  await p.click('#evRaw > summary');
  const result=await p.innerText('#evEvidence');
  assert.match(result,/在线轨迹不留存回答正文/);
  assert.match(result,/运行已完成且回答非空/);
  assert.doesNotMatch(result,/没有回答/);
}

async function run(){
  assert.ok(process.env.CW_SOAK==='isolated'&&/^http:\/\/127\.0\.0\.1:\d+$/.test(base)
    &&owner&&review&&owner!==review&&/^[a-z][a-z0-9-]*@[1-9]\d*$/.test(model),
    'Supply two independent credentials and a fixture model in an isolated loopback lab');
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{
    const p=await login(browser,owner), peer=await login(browser,review);
    const card=await publish(p,ticket,true);
    await card.getByRole('button',{name:'开始对话'}).click();
    await decide(p,peer,true);
    await p.click('#fresh');
    await decide(p,peer,false);
    console.log('PASS wizard, save and review return, approval, tool receipt, rejection',ticket);
    await p.click('#nav [data-go=home]');
    await publish(p,chat,false);
    await evaluate(p);
    assert.deepEqual(failures,[]);
    console.log('PASS pre-queue denial, one-case replay and LIVE business failure with redacted answer',chat);
  }finally{await browser.close();}
}
run().catch(e=>{
  const detail=String(e.message).split('\n').slice(0,6).join(' ').slice(0,280);
  const safe=[owner,review].filter(Boolean).reduce((s,t)=>s.replaceAll(t,'***'),detail);
  console.error('FAIL',phase,safe,failures);
  process.exitCode=1;
});
