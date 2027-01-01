'use strict';
// Standalone lab, hosted reader and service hand-offs. No developer credentials required.
const {chromium} = require('playwright');
const {readFileSync, existsSync} = require('node:fs');
const {resolve} = require('node:path');
const {pathToFileURL} = require('node:url');
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const root = resolve(__dirname,'..');
const file = name => resolve(root,'docs',name);
const read = name => readFileSync(name,'utf8');
const lesson = 'architecture-lab.html';
const source = read(file(lesson));
const served = 'http://127.0.0.1:58900/learn/';
const reader = read(resolve(root,'server/src/main/resources/lesson-links.js'));
for(const pom of ['services/studio/pom.xml','server/pom.xml'])
  assert.ok(read(resolve(root,pom)).includes('<include>'+lesson+'</include>'));
assert.ok(reader.includes('"/learn/'+lesson+'"'));
const facts = JSON.parse(read(file('verification/131/functional.json'))).finalRebuild;
assert.deepEqual(facts.statuses['model.generate'],{200:15,502:2,503:6});
const replies = ['model','model-2'].map(node=>facts.generateReplies['runtime -> '+node+' / model.generate']);
assert.ok(source.includes('分别留下 '+replies.join(' 和 ')+' 次生成回复'));
const build=read(resolve(root,'pom.xml'));
for(const property of ['spring-ai','dubbo','graph']){
  const value=build.split('<'+property+'.version>')[1].split('<')[0];
  assert.ok(source.includes(value),property+' version');
}
for(const type of ['RunApi.submit','RunStore.create','Worker.execute','RunStore.start','GraphRunner.run',
  'RetrievalEngine.prepare','EvidenceGate.check','ToolRuntime.bind','ToolApprovals.authorize','PoolRouter.invoke',
  'ChatGateway.invoke','EvalReports.summarize','RegressionGate.verify','Catalog.publish']){
  assert.ok(source.includes('<code>'+type+'</code>'),type);
  const [name,method]=type.split('.');
  const dir={RunApi:'runtime',RunStore:'runtime',Worker:'runtime',GraphRunner:'runtime',
    RetrievalEngine:'knowledge',EvidenceGate:'knowledge',ToolRuntime:'tool',ToolApprovals:'tool',
    PoolRouter:'model',ChatGateway:'model',EvalReports:'evaluation',RegressionGate:'evaluation',Catalog:'catalog'}[name];
  const java=require('./lesson_source.cjs')(dir+'/'+name+'.java');
  assert.match(java,new RegExp('\\b'+method+'\\s*\\('),type);
}
const urls = [...source.matchAll(/href="([^"]+)"/g)].map(x=>x[1]);
for(const url of urls) {
  const [name,id] = url.split('#');
  const path = file(name||lesson);
  assert.ok(existsSync(path),url);
  if(name==='learn.html'&&id)assert.equal(id,'month/4');
  else if(id)assert.ok(read(path).includes('id="'+id+'"'),url);
}
const exam = source.match(/const questions=\[([\s\S]+?)\n\];/)[1];
assert.equal(exam.split('\n').filter(line=>line.trim().startsWith('[')).length,6);

async function exercise(page){
  await page.locator('#exam fieldset').first().waitFor();
  const ids = await page.locator('[id]').evaluateAll(nodes=>nodes.map(n=>n.id));
  assert.equal(new Set(ids).size,ids.length);
  for(const [i,word] of ['引用','复核人通过','调用应为 0','Last-Event-ID'].entries()){
    await page.locator('#scenario button').nth(i).click();
    const text=await page.innerText('#scene');
    assert.ok(text.includes(word),text);
    assert.equal(await page.locator('#scenario button[aria-pressed=true]').count(),1);
  }
  const result = ()=>page.innerText('#result');
  assert.match(await result(),/120 单/);
  await page.fill('#keys','5');
  assert.match(await result(),/120 单/);
  await page.fill('#seconds','0');
  assert.match(await result(),/请检查/);
  for(const [i,capacity] of [120,240,50].entries()){
    await page.locator('#presets button').nth(i).click();
    assert.ok((await result()).startsWith(capacity+' 单'));
  }
  await page.fill('#groups','30');
  assert.match(await result(),/最多 64/);
  await page.locator('#presets button').first().click();
  await page.fill('#rpm','80');
  assert.match(await result(),/40 单.*RPM/s);
  await page.click('#grade');
  assert.match(await page.innerText('#score'),/未答 6 题/);
  await page.check('[name=q0][value="0"]');
  await page.click('#grade');
  assert.equal(await page.locator('.retry').count(),6);
  for(const [i,n] of [1,0,2,1,0,2].entries())await page.check('[name=q'+i+'][value="'+n+'"]');
  await page.click('#grade');
  assert.equal(await page.locator('.good').count(),6);
  await page.click('#again');
  assert.equal(await page.locator('input:checked').count(),0);
  await page.locator('details').evaluateAll(nodes=>nodes.forEach(d=>d.open=true));
  for(const width of [1440,941,761,740,390,320]){
    await page.setViewportSize({width,height:920});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow '+width);
    assert.equal(await page.locator('.chart svg').isVisible(),width>760);
    assert.equal(await page.locator('.small-map').isVisible(),width<=760);
    if(process.env.CW_LESSON_SNAPSHOT&&width===1440&&page.url().startsWith('file:')){
      await page.locator('.chart').screenshot({path:resolve(root,'.run/work/learn131/map.png')});
    }
  }
}

async function verify(browser){
  const page=await browser.newPage({viewport:{width:1280,height:900}});
  const errors=[];
  page.setDefaultTimeout(6000);
  page.on('pageerror',e=>errors.push(e.message));
  page.on('console',m=>{if(m.type()==='error')errors.push(m.text());});
  // Mimic LearningPages' response and CSP in-process. Never connect to a live portal.
  await page.route(/^https?:/,route=>{
    const req=route.request(), url=req.url();
    if(![served+lesson,served+'learn.html'].includes(url)){
      errors.push(url);return route.abort();
    }
    const text=read(file(url.slice(served.length))).replace('</body>','<script>'+reader+'</script></body>').replace(/\r\n?/g,'\n');
    const hashes=[...text.matchAll(/<script(?:\s[^>]*)?>([\s\S]*?)<\/script\s*>/gi)]
      .map(m=>"'sha256-"+createHash('sha256').update(m[1]).digest('base64')+"'");
    return route.fulfill({body:text,contentType:'text/html;charset=utf-8',
      headers:{'Content-Security-Policy':"default-src 'none'; connect-src 'none'; img-src data:; style-src 'unsafe-inline'; script-src "+hashes.join(' ')}});
  });
  await page.goto(pathToFileURL(file(lesson)).href);
  await exercise(page);
  await page.goto(served+'learn.html#month/4');
  await page.waitForFunction(()=>document.querySelector('#archStep')?.getAttribute('href')==='architecture-lab.html#map');
  await page.locator('a[href="architecture-lab.html#map"]').first().click();
  await page.waitForURL(served+lesson+'#map');
  await exercise(page);
  await page.locator('a[href="#offline-source"]').first().click();
  await page.waitForSelector('dialog[open] code');
  assert.match(await page.innerText('dialog code'),/openapi\.json/);
  assert.deepEqual(errors,[]);
  console.log('PASS architecture lesson · file + simulated web CSP, navigation, 4 cases, quota boundaries, 6 questions, 6 widths, no external traffic');
}
(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{await verify(browser);}finally{await browser.close();}
})().catch(err=>{console.error(err);process.exitCode=1;});
