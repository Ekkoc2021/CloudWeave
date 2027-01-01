'use strict';
// No server, credentials, model calls or training data are required.
const assert = require('node:assert/strict');
const {readFileSync, existsSync} = require('node:fs');
const {resolve} = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require('playwright');

const root = resolve(__dirname,'..'), docs = resolve(root,'docs');
const read = name => readFileSync(resolve(docs,name),'utf8');
const url = pathToFileURL(resolve(docs,'learn.html')).href;
const marker = /const lessons=(\[[\s\S]*?\]);/;
const lessons = JSON.parse(read('learn.html').match(marker)[1]);
const checkLink = href => {
  const [file,hash] = href.split('#');
  assert.match(file,/^[a-z0-9-]+\.html$/);
  assert.ok(existsSync(resolve(docs,file)),file);
  if(hash){
    assert.match(hash,/^[\w-]+$/);
    // A data-id is not a fragment target. Exercise rendered links as well.
    assert.ok(new RegExp('\\sid=["\\x27]'+hash+'["\\x27]').test(read(file)),href);
  }
};
function sources(){
  const links=Array.from(read('trace-lab.html').matchAll(/([\w/-]+\/java\/io\/cloudweave\/([a-z]+\/[A-Za-z0-9]+\.java)) → (\w+)/g));
  assert.ok(links.length>=14);
  for(const [,displayed,file,method] of links){
    const source=require('./lesson_source.cjs')(file,displayed);
    assert.match(source,new RegExp('\\b'+method+'\\s*\\('),file+' '+method);
  }
  assert.equal(lessons.length,45);
  assert.equal(new Set(lessons.map(l=>l.title)).size,45);
  for(const l of lessons){
    checkLink(l.href);
    assert.match(l.source,/^[a-z]+\/[A-Za-z0-9]+\.java$/);
    assert.match(l.symbol,/^\w+$/);
    const source=require('./lesson_source.cjs')(l.source,l.module+l.source);
    // Restrict to the declared owner so another class in this file cannot mask a stale link.
    const owner=l.owner||l.source.split('/')[1].slice(0,-5);
    const type=owner.split('.').at(-1), indent=owner.includes('.')?'    ':'';
    const start=source.search(new RegExp('^'+indent+'(?:(?:public|private|static|final|abstract|protected) )*(?:class|interface|enum|record) '+type+'\\b','m'));
    assert.ok(start>=0,owner);
    const region=source.slice(start).split(new RegExp('^'+indent+'}','m'))[0];
    assert.match(region,new RegExp('^'+indent+'    (?:[\\w$<>?,.\\[\\]]+ )+'+l.symbol+'\\(','m'),l.source+' '+l.symbol);
    assert.equal(l.options.length,3);
    assert.equal(new Set(l.options).size,3);
    assert.ok(l.options[l.answer] && l.why && l.task && l.expected && l.hint);
  }
}
async function narrow(page,width){
  await page.setViewportSize({width,height:880});
  const overflow=await page.evaluate(()=>({
    body:document.documentElement.scrollWidth-innerWidth,
    code:document.querySelector('#path').scrollWidth-document.querySelector('#path').clientWidth
  }));
  assert.ok(overflow.body<=1&&overflow.code<=1, width+' px overflow '+JSON.stringify(overflow));
}
async function practice(page,index){
  const q=lessons[index];
  assert.equal(await page.innerText('#topic'),q.title);
  assert.ok(await page.isDisabled('#complete'));
  await page.check('input[name=choice][value="'+((q.answer+1)%3)+'"]');
  await page.click('#check');
  assert.match(await page.innerText('#feedback'),/^再想一想/);
  await page.check('#practice');
  assert.ok(await page.isDisabled('#complete'));
  await page.check('input[name=choice][value="'+q.answer+'"]');
  await page.click('#check');
  assert.match(await page.innerText('#feedback'),/^答对了/);
  assert.ok(await page.isEnabled('#complete'));
  await page.click('#complete');
  assert.match(await page.innerText('#state'),/已完成/);
}
async function checkDestinations(browser){
  const context=await browser.newContext({offline:true,viewport:{width:390,height:840}});
  const portal=await context.newPage(), reader=await context.newPage(), errors=[];
  for(const page of [portal,reader]){
    page.setDefaultTimeout(3500);
    page.on('pageerror',e=>errors.push(e.message));
    page.on('request',req=>{if(!req.url().startsWith('file:'))errors.push(req.url());});
  }
  async function open(href){
    checkLink(href);
    const target=new URL(href,url);
    await reader.goto(target.href);
    if(target.hash){
      const part=reader.locator(target.hash);
      await part.waitFor({state:'visible'});
      assert.equal(await part.count(),1,href);
    }
  }
  try{
    await portal.goto(url);
    const first=await portal.locator('.start-here a').evaluateAll(links=>links.map(a=>a.getAttribute('href')));
    assert.deepEqual(first,['trace-lab.html','telecom-identity.html#steps','identity-lab.html']);
    for(const href of first)await open(href);
    for(const name of ['week','month','career']){
      await portal.goto(url+'#'+name+'/1');
      for(const id of ['exam','finalExam'])
        assert.equal(await portal.locator('#'+id).getAttribute('href'),'outcomes.html#'+name);
    }
    const scenarios=[22,5,26,13,33,14,19,7,31];
    const extensions=[];
    for(const [index,l] of lessons.entries()){
      const day=index+1;
      await portal.goto(url+'#career/'+day);
      await portal.waitForFunction(t=>document.getElementById('topic').textContent===t,l.title);
      if(day===6)assert.match(await portal.innerText('#symbol'),/ApiOutput\.View\.negotiate/);
      if(day===21)assert.match(await portal.innerText('#symbol'),/TicketOutbox\.resolve/);
      const href=await portal.locator('#link').getAttribute('href');
      assert.equal(href,l.href);
      const arch=await portal.locator('#archStep').getAttribute('href');
      checkLink(arch);
      assert.match(arch,/^architecture-lab\.html#/);
      assert.equal(await portal.innerText('#path'),l.module+l.source);
      await open(href);
      if(day>=31 && day<=39){
        const card='case'+scenarios[day-31];
        assert.equal(await reader.locator('article:visible').getAttribute('id'),card,href);
        assert.equal(await reader.locator('#list [aria-current=true]').getAttribute('href'),'#'+card);
      }
      if(await portal.locator('#branch').isVisible()){
        extensions.push(day);
        await open(await portal.locator('#branch a').getAttribute('href'));
      }
    }
    assert.deepEqual(extensions,[13,16,24,29,32,44,45]);
    for(const n of scenarios){
      await reader.goto(new URL('evaluation-scenarios.html#'+n,url).href);
      await reader.locator('#case'+n).waitFor({state:'visible'});
    }
    assert.deepEqual(errors,[]);
    console.log('PASS 3 start points, 45 rendered destinations, 7 follow-ups, 9 active scenarios and legacy bookmarks');
  }finally{await context.close();}
}
async function verify(browser){
  const page=await browser.newPage({viewport:{width:1440,height:920}});
  page.setDefaultTimeout(5000);
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route(/^https?:/,r=>{errors.push('External request');return r.abort();});
  await page.goto(url);
  assert.equal(await page.locator('#days button').count(),7);
  assert.ok(await page.isHidden('#consoleLink'));
  for(const href of await page.locator('a[target=_blank]:visible').evaluateAll(a=>a.map(x=>x.getAttribute('href'))))checkLink(href);
  const keys=await page.evaluate(()=>Array.from(document.querySelectorAll('[id]'),x=>x.id));
  assert.equal(keys.length,new Set(keys).size);
  await page.click('#first-agent summary');
  const start=await page.innerText('#first-agent');
  for(const step of ['生成专线演示草稿','分步配置','保存并发布','按运行号复盘','审批'])assert.ok(start.includes(step));
  await page.click('#first-agent summary');
  await page.click('#fieldLab > summary');
  assert.equal(await page.locator('#fieldRubric li').count(),1);
  assert.match(await page.innerText('#fieldLab'),/独立复核人/);
  await page.click('#fieldLab details summary');
  assert.match(await page.innerText('#fieldLab'),/生成空模板/);
  await narrow(page,320);
  await page.setViewportSize({width:1440,height:960});
  await page.click('#fieldLab > summary');
  await page.click('#compare summary');
  assert.match(await page.innerText('#expect'),/回执/);
  await practice(page,0);
  await page.click('#resume');
  assert.equal(await page.innerText('#topic'),lessons[1].title);
  await page.click('[data-track=month]');
  assert.equal(await page.locator('#days button').count(),30);
  assert.ok(!(await page.innerText('#state')).includes('已完成'));
  await page.fill('#query','RRF');
  assert.equal(await page.locator('#days button').count(),1);
  await page.click('#days button');
  assert.match(await page.innerText('#path'),/Ranking\.java/);
  await page.click('#copy');
  await page.waitForFunction(()=>document.getElementById('copyState').textContent.length>0);
  await practice(page,8);
  // A clean URL must restore the position and the verified lesson, but not the answers.
  await page.goto('about:blank');
  await page.goto(url);
  assert.match(await page.innerText('#path'),/Ranking\.java/);
  assert.match(await page.innerText('#state'),/已完成/);
  assert.equal(await page.locator('input[name=choice]:checked').count(),0);
  await page.check('#unfinished');
  assert.equal(await page.locator('#days button').count(),29);
  await page.click('#clear');
  await page.click('#confirm [value=cancel]');
  assert.match(await page.innerText('#state'),/已完成/);
  await page.click('#clear');
  await page.click('#reset');
  await page.waitForFunction(()=>document.querySelector('[data-track=month] progress').value===0);
  assert.equal(await page.locator('#fieldRubric li').count(),2);
  assert.equal(await page.locator('[data-track=week] progress').evaluate(el=>el.value),1);
  await page.click('[data-track=career]');
  assert.equal(await page.locator('#days button').count(),45);
  assert.equal(await page.locator('#fieldRubric li').count(),3);
  await page.click('[data-scope=code]');
  assert.equal(await page.locator('#shelf button').count(),45);
  for(const width of [1440,940,740,390,320])await narrow(page,width);
  await page.fill('#lookup','RegressionGate.verify');
  assert.equal(await page.locator('#shelf button').count(),1);
  await page.click('#shelf button');
  assert.equal(await page.innerText('#topic'),lessons[24].title);
  await narrow(page,320);
  await page.fill('#lookup','SSE');
  await page.click('[data-scope=words]');
  await page.click('#shelf button');
  assert.equal(await page.innerText('#topic'),lessons[6].title);
  await page.click('#toggleDays');
  assert.ok(await page.isVisible('#days'));
  await page.fill('#query','<img src=x onerror=alert(1)>');
  assert.equal(await page.locator('#days img,#days button').count(),0);
  const snapshot=await page.evaluate(()=>localStorage.getItem('cloudweave.learn.v1'));
  assert.ok(snapshot && !snapshot.includes('img') && !snapshot.includes('SSE'));
  await page.goto(url+'#career/45');
  await page.waitForFunction(()=>document.querySelector('#link').getAttribute('href')==='interview.html#story');
  assert.ok(await page.isDisabled('#next'));
  await narrow(page,320);
  await page.evaluate(()=>localStorage.setItem('cloudweave.learn.v1','{'));
  await page.goto('about:blank');
  await page.goto(url);
  assert.equal(await page.innerText('#topic'),lessons[0].title);
  await page.addInitScript(()=>Object.defineProperty(window,'localStorage',{get(){throw Error('disabled');}}));
  await page.reload();
  assert.match(await page.innerText('#storeNote'),/当前页面/);
  await practice(page,0);
  assert.deepEqual(errors,[]);
  console.log('PASS trace lab Java references, 45 course links and Java symbols, 7/30/45 plans, quiz, route reset, search, storage fallback, 1440/940/740/390/320');
}
(async()=>{
  sources();
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  try{await verify(browser);await checkDestinations(browser);}finally{await browser.close();}
})().catch(error=>{console.error(error);process.exitCode=1;});
