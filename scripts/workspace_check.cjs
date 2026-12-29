'use strict';
const assert=require('node:assert/strict');
const {chromium}=require('playwright');
const path=require('node:path');
const {CW_TEST_URL:url,CW_SOAK,CW_ADMIN_TOKEN:owner,CW_REVIEW_TOKEN:reviewer,CW_CHROME:chrome}=process.env;
if(CW_SOAK!=='isolated'||url!=='http://127.0.0.1:18357'||!owner||!reviewer||owner===reviewer)
  throw Error('Require two isolated fixture identities');
const timings={},errors=[];
let mark='login';
async function actor(browser,token){
  const p=await browser.newPage({viewport:{width:1440,height:940}});
  p.setDefaultTimeout(10000);
  p.on('dialog',d=>d.accept());
  p.on('pageerror',e=>{errors.push(e.name);console.error(e.message.slice(0,100));});
  p.on('response',r=>{if(r.status()>=400&&r.status()!==409)console.log(r.status(),new URL(r.url()).pathname);});
  await p.goto(url);
  await p.fill('#token',token);
  await p.click('#login button');
  await p.waitForSelector('#home');
  return p;
}
async function shot(p,label){
  if(process.env.CW_UI_SHOTS)await p.screenshot({path:path.join(process.env.CW_UI_SHOTS,label+'.png')});
}
async function fits(p){
  assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'horizontal scroll');
}
(async()=>{
 const browser=await chromium.launch({headless:true,executablePath:chrome});
 try{
   const p=await actor(browser,owner),q=await actor(browser,reviewer);
   await shot(p,'home');
   mark='template';
   const t=Date.now();
   await p.click('#starterCards [data-mode=AGENT]');
   await p.waitForSelector('#settings');
   timings.editorMs=Date.now()-t;
   const key=await p.inputValue('#key');
   const model=await p.locator('#modelRef option').evaluateAll(xs=>xs.map(x=>x.value).find(x=>/^no-tool-.*@1$/.test(x)));
   assert.ok(model,'Run remediation_check first');
   await p.fill('#name','专线查单 · '+key.slice(-4));
   await p.fill('#instructions','受理专线工单查询。只使用获准的查询工具，必要时追问工单号。');
   await p.selectOption('#modelRef',model);
   await p.uncheck('.toolEnabled[value=current_date]');
   await p.check('.toolEnabled[value=lookup_ticket]');
   await p.check('.toolRequired[value=lookup_ticket]');
   assert.equal(await p.inputValue('#inputNames'),'workOrderId');
   await p.selectOption('#ruleList select','SINGLE');
   assert.equal(await p.inputValue('#ruleList select'),'SINGLE');
   await p.fill('#testMessage','MCP09');
   await p.locator('#debugParams').evaluate(node=>node.open=true);
   await p.fill('#testInputs','{"workOrderId":"WO-21"}');
   await p.click('#studioPreview');
   await p.locator('#studioStatus').filter({hasText:'预检通过'}).waitFor();
   await p.locator('#callPolicy').scrollIntoViewIfNeeded();
   await shot(p,'tools');
   await p.setViewportSize({width:390,height:844});await fits(p);await shot(p,'mobile');
   await p.setViewportSize({width:1440,height:940});
   mark='publish';
   const save=Date.now();
   await p.click('[form=settings][value=publish]');
   const card=p.locator('#cards .card').filter({hasText:key});
   await card.waitFor();timings.savePublishRefreshMs=Date.now()-save;
   await card.getByRole('button',{name:'接口'}).click();
   await p.waitForSelector('#integration[open]');
   assert.ok((await p.innerText('#integrationExample')).includes('/v1/agents/'+key+'/runs'));
   assert.ok(!(await p.innerText('#integrationExample')).includes(owner));
   await p.click('#integration button');
   await card.getByRole('button',{name:'开始对话'}).click();
   await p.fill('#fields input','WO-21');await p.fill('#message','MCP09');
   mark='request approval';
   await p.click('#send');await p.waitForSelector('#chatApproval strong');
   assert.match(await p.innerText('#chatApproval'),/等待复核/);
   mark='review';
   await q.click('#nav [data-go=reviews]');
   await q.click('[data-tab=call]');
   const ticket=q.locator('.approvalItem').filter({hasText:key});
   await ticket.waitFor();await ticket.locator('textarea').fill('已核对合成工单与只读权限');
   await shot(q,'review');
   await q.setViewportSize({width:390,height:844});await fits(q);
   await ticket.getByRole('button',{name:'同意调用'}).click();
   await ticket.waitFor({state:'hidden'});
   await q.click('[data-tab=history]');
   await q.locator('.approvalItem').filter({hasText:key}).waitFor();
   mark='approved execution';
   await p.getByRole('button',{name:'刷新审批状态'}).click();
   await p.getByRole('button',{name:'执行已批准的请求'}).click();
   await p.locator('#progress').filter({hasText:'completed'}).waitFor();
   assert.deepEqual(errors,[]);
   console.log('PASS browser template, inferred argument, preflight, atomic save, publish, separate approval, history, execution, phone');
   console.log(JSON.stringify(timings));
 }finally{await browser.close();}
})().catch(e=>{console.log(mark,String(e.message).split('\n').slice(0,4).join(' ').slice(0,280));process.exitCode=1;});
