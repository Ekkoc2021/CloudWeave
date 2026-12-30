// Local disposable server + test-resilience.json + vector fixture.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const root = 'http://127.0.0.1:8186';
const id = 'panel-'+Date.now().toString(36);
const errors = [];
async function check(browser){
  const p = await browser.newPage({viewport:{width:1440,height:920}});
  p.setDefaultTimeout(10000);
  p.on('pageerror',e=>errors.push(e.name));
  p.on('dialog',d=>d.accept());
  const token=process.env.CW_ADMIN_TOKEN;
  const headers={Authorization:'Bearer '+token};
  for(const [suffix,kind,model,provider] of [['-e','EMBEDDING','index-only','lab-vector'],['-c','CHAT','ok','lab']]){
    const res=await p.request.put(root+'/admin/models/'+id+suffix,{headers,data:{
      expectedRevision:0,enabled:true,config:{name:id,kind,model,provider,streaming:false,tools:false,
        ...(kind==='CHAT'?{maxTokens:256}:{})}}});
    assert.equal(res.status(),200);
  }
  const click=sel=>p.click('#'+sel), fill=(sel,v)=>p.fill('#'+sel,v), select=(sel,v)=>p.selectOption('#'+sel,v);
  const ready=sel=>p.waitForSelector('#'+sel);
  async function mobile(){
    await p.setViewportSize({width:390,height:844});
    assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'mobile width');
  }
  await p.goto(root);
  await fill('token',token);
  await click('login button');
  await ready('home');
  await click('nav [data-go=kb]');
  await click('jobsTab');
  await p.setInputFiles('#ingestFile',{name:'manual.txt',mimeType:'text/plain',buffer:Buffer.from('INDEX_MARK 光纤专线测试资料。'.repeat(20))});
  await fill('chunkSize','200');
  await fill('chunkOverlap','30');
  await click('previewFile');
  await ready('chunkPreview p:nth-child(2)');
  await fill('jobKb',id);
  await fill('jobDoc','one');
  await fill('jobTitle','光纤专线测试资料');
  await select('jobModel',id+'-e@1');
  await click('fileImport .primary');
  await ready('jobList p:has-text("'+id+'")');
  for(let i=0;i<20 && !await p.isVisible('#jobList p:has-text("'+id+'"):has-text("已入库")');i++){
    await p.waitForTimeout(250);
    await click('refreshJobs');
  }
  await ready('jobList p:has-text("'+id+'"):has-text("已入库")');
  await mobile();
  await click('planTab');
  await fill('planKey',id);
  await fill('planName','光纤');
  await select('retrievalMode','RERANK');
  await p.check('#rerankFallback');
  await fill('minRerank','0.5');
  assert.ok(await p.isDisabled('#rerankFallback')&&!await p.isChecked('#rerankFallback'));
  await select('retrievalMode','KEYWORD');
  await fill('hotSeconds','60');
  await p.check('#evidenceEnabled');
  await p.check('#requireTopic');
  await click('entityAdd');
  await p.fill('#entityGroups .dimensionName','营业点');
  await p.fill('#entityGroups .dimensionTriggers','门店|营业厅');
  await p.fill('#entityGroups .dimensionValues','北城|北区店\n西城|西区店');
  await fill('minCoverage','0.1');
  await fill('evidenceTopics','光纤|光缆\n国际漫游|境外漫游');
  await click('planForm .primary');
  await ready('planVersions .row');
  assert.equal(await p.inputValue('#entityGroups .dimensionName'),'营业点');
  assert.equal(await p.inputValue('#entityGroups .dimensionTriggers'),'门店|营业厅');
  assert.equal(await p.inputValue('#entityGroups .dimensionValues'),'北城|北区店\n西城|西区店');
  assert.ok(await p.isChecked('#exactIdentifiers')&&await p.isChecked('#requireTopic'));
  assert.equal(await p.inputValue('#evidenceTopics'),'光纤|光缆\n国际漫游|境外漫游');
  await mobile();
  await click('contentTab');
  await fill('lookup',id);
  await fill('query','光纤');
  await select('testPlan',id+'@1');
  for(let i=0;i<3;i++){
    await Promise.all([p.waitForResponse(r=>r.url().endsWith('/'+id+'/search')&&r.ok()),click('retrieve button')]);
  }
  await ready('hits small:has-text("热点命中")');
  assert.match(await p.innerText('#hits'),/向量调用 0/);
  await fill('query','光纤 X7');
  await click('retrieve button');
  await ready('hits small:has-text("型号或编号不符")');
  assert.match(await p.innerText('#hits'),/0 个命中/);
  await mobile();
  await click('toggleNav');
  await click('nav [data-go=edit]');
  await fill('key',id);
  await fill('name','光纤助手');
  await select('mode','RAG');
  await select('modelRef',id+'-c@1');
  await fill('knowledgeBase',id);
  await select('retrievalRef',id+'@1');
  await fill('instructions','依据资料回答并引用来源。');
  await p.click('button[form=settings][value=publish]');
  await ready('home');
  const agent=await p.request.get(root+'/admin/agents/'+id,{headers});
  assert.equal((await agent.json()).spec.retrievalRef,id+'@1');
  await click('toggleNav');
  await click('nav [data-go=kb]');
  const doc='#documents .row:has-text("'+id+'/one")';
  await p.click(doc+' button');
  await p.waitForSelector(doc,{state:'detached'});
  assert.deepEqual(errors,[]);
  console.log('PASS file preview, queued chunks, plan, threshold guard, hot hit, publish, delete, 390px');
}
(async()=>{
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try { await check(browser); }
  catch(e){ console.error(e.name,e.message.split('Call log:')[0].replaceAll(process.env.CW_ADMIN_TOKEN,'***'),e.stack.match(/retrieval_ui_check.cjs:\d+/g),errors);process.exitCode=1; }
  finally {await browser.close();}
})();
