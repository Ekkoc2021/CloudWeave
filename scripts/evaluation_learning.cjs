// Offline checks for the learning path, evidence inventory and interview practice.
'use strict';
const {chromium}=require('playwright');
const {resolve}=require('node:path');
const {pathToFileURL}=require('node:url');
const fs=require('node:fs');
const assert=require('node:assert/strict');
const docs=resolve(__dirname,'../docs');
async function main(){
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try{
    const page=await browser.newPage({offline:true,reducedMotion:'reduce'});
    const problems=[];
    page.on('pageerror',e=>problems.push(e.message));
    page.on('request',r=>{if(!r.url().startsWith('file:'))problems.push('external request');});
    const by=id=>page.locator('#'+id);
    const count=()=>page.locator('article:visible').count();
    const open=async name=>{
      await page.goto(pathToFileURL(resolve(docs,'evaluation-'+name+'.html')).href);
      const ids=await page.locator('[id]').evaluateAll(ns=>ns.map(n=>n.id));
      assert.equal(new Set(ids).size,ids.length);
      const hrefs=await page.locator('a[href]').evaluateAll(ns=>ns.map(n=>n.getAttribute('href')));
      for(const href of new Set(hrefs)){
        const [path,hash]=href.split('#');
        if(!path){assert.ok(ids.includes(hash),href);continue;}
        const file=resolve(docs,path);
        assert.ok(fs.existsSync(file),href);
        if(hash)assert.ok(fs.readFileSync(file,'utf8').includes('id="'+hash+'"'),href);
      }
      console.log(name,hrefs.length,'links');
    };
    const fits=async(width,name)=>{
      const w=await page.evaluate(()=>document.documentElement.scrollWidth);
      assert.ok(w<=width+1,name+' '+w+' > '+width);
    };
    for(const width of [1366,390,320]){
      await page.setViewportSize({width,height:860});
      await open('start');
      const stages=await by('path').locator('a').evaluateAll(links=>links.map(a=>a.getAttribute('href'))
        .filter(file=>/^evaluation-[0-9]+[.]html$/.test(file)).sort());
      assert.deepEqual(stages,Array.from({length:24},(_,k)=>'evaluation-'+(31+k)+'.html'));
      await by('response').selectOption({index:2});
      assert.match(await by('explain').innerText(),/超时|失败/);
      await by('role').selectOption('0.95');
      assert.match(await by('decision').innerText(),/阻断/);
      await page.locator('details').evaluateAll(ds=>ds.forEach(d=>d.open=true));
      await fits(width,'start');
      await open('review');
      assert.equal(await count(),39);
      const topics=await page.locator('article small:first-child').allTextContents();
      assert.equal(new Set(topics.map(t=>t.split('　/　')[1])).size,22);
      await fits(width,'review');
      for(const [level,n] of [['已实现',20],['部分实现',15],['未实现',4],['本轮变化',5]]){
        await by('level').selectOption(level);
        assert.equal(await count(),n,level);
      }
      await by('reset').click();await by('query').fill('ext06');assert.equal(await count(),2);
      await by('reset').click();await by('where').selectOption('待配置');assert.equal(await count(),12);
      await open('scenarios');
      assert.equal(await page.locator('article').count(),40);
      await by('mark').click();await by('next').click();await by('wrong').check();
      assert.ok(await by('case1').isVisible());
      await by('mark').click();assert.ok(await by('empty').isVisible());
      await by('all').click();await by('random').click();assert.ok(!await by('case1').isVisible());
      await by('group').selectOption('调度与上线');
      assert.equal(await page.locator('#list a:visible').count(),5);
      await by('all').click();
      await by('search').fill('WO-210');assert.ok(await by('case4').isVisible());
      await by('all').click();
      const checks=await page.evaluate(()=>{
        const cards=[...document.querySelectorAll('article')];
        return cards.map((card,i)=>{
          document.querySelectorAll('#list a')[i].click();
          const items=card.querySelectorAll('details');
          const closed=items.length===2&&[...items].every(d=>!d.open);
          items.forEach(d=>d.open=true);
          return closed&&!card.hidden&&card.innerText.length>140&&document.documentElement.scrollWidth<=innerWidth+1;
        });
      });
      assert.deepEqual(checks,Array(40).fill(true));
      await page.reload();assert.ok(await by('case40').isVisible());
      await page.emulateMedia({media:'print'});
      assert.equal(await count(),40);
      await page.emulateMedia({media:'screen'});
      console.log('PASS',width,'39 entries, 22 chapters, 40 scenarios and deep links');
    }
    assert.deepEqual(problems,[]);
  }finally{await browser.close();}
}
main().catch(e=>{console.error(e);process.exitCode=1;});
