// Runs on a disposable local project and uses live chat & embedding quota.
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const tag = Date.now().toString(36);
const root = 'http://127.0.0.1:8186';
async function test(p) {
  const errors=[];
  p.on('pageerror',err=>errors.push(err.name));
  p.on('dialog',d=>d.accept());
  p.setDefaultTimeout(18000);
  const fill=(id,v)=>p.fill('#'+id,v);
  const click=id=>p.click('#'+id);
  const select=(id,v)=>p.selectOption('#'+id,v);
  const ready=selector=>p.waitForSelector(selector,{timeout:85000});
  await p.goto(root);
  await fill('token',process.env.CW_ADMIN_TOKEN);
  await click('login button');
  await ready('#nav');
  await click('nav [data-go=models]');
  const chat='chat-'+tag, embed='embed-'+tag, kb='manual-'+tag;
  for(const [key,kind] of [[chat,'CHAT'],[embed,'EMBEDDING']]){
    await click('newModel');
    await fill('modelKey',key);
    await fill('modelName','验证 '+key);
    await select('modelKind',kind);
    await select('provider',kind==='CHAT'?'chat':'embed');
    await click('modelForm .primary');
    await ready('#modelHistory button:text-is("探测")');
    await click('modelHistory button:text-is("探测")');
    await ready('#probeResult:text("OK")');
    console.log('PASS',kind,'probe');
  }
  await click('nav [data-go=kb]');
  await fill('kbKey',kb);
  await select('embeddingRef',embed+'@1');
  await fill('docKey','workflow');
  await fill('docTitle','测试流程');
  await fill('docText','模拟青禾工单的升级代号为 QH73，查询 WO-21 后应同时报告原始工单状态和升级代号。');
  await click('ingest button');
  await ready('#embeddingRef:disabled');
  assert.equal(await p.inputValue('#embeddingRef'),embed+'@1');
  await fill('query','青禾工单');
  await click('retrieve button');
  await ready('#hits p:text("QH73")');
  console.log('PASS knowledge pinned to embedding version');
  // additional stage assertions
  assert.deepEqual(errors,[]);
}
(async()=>{
  const b=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  const p=await b.newPage({viewport:{width:1320,height:900}});
  try { await test(p); }
  catch (err) {
    console.error(err.name,err.message.split('Call log:')[0].replaceAll(process.env.CW_ADMIN_TOKEN,'***'),
      await p.textContent('#notice'),await p.textContent('#probeResult'));
    process.exitCode=1;
  } finally { await b.close(); }
})();
