const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const file=data=>({name:'round.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(data))});
async function save(page, button) {
  const [download]=await Promise.all([page.waitForEvent('download'),page.click(button)]);
  const bytes=[];
  for await(const chunk of await download.createReadStream())bytes.push(chunk);
  return JSON.parse(Buffer.concat(bytes).toString('utf8'));
}

(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  const page=await browser.newPage({viewport:{width:1366,height:860}});
  const errors=[];
  page.on('pageerror',e=>errors.push(e.name));
  page.setDefaultTimeout(10000);
  try {
    await page.goto('http://127.0.0.1:8186');
    await page.fill('#token',process.env.CW_ADMIN_TOKEN);
    await page.click('#login button');
    await page.click('#blindOpen');
    await page.waitForLoadState('networkidle');
    let requests=0;
    await page.route(/^https?:/,r=>{requests++;return r.abort();});
    const packet='a'.repeat(32), first='b'.repeat(32), second='c'.repeat(32);
    const data={packet,groups:[
      {question:'甲 <img src="/invalid">',options:[{code:first,body:'证据一'}]},
      {question:'乙',options:[{code:second,body:'无关项'}]}
    ]};
    await page.setInputFiles('#blindFile',file({...data,ranking:[]}));
    await page.locator('#blindMessage').filter({hasText:'仅支持'}).waitFor();
    await page.setInputFiles('#blindFile',file(data));
    await page.fill('#blindAlias','tester01');
    await page.check('#blindChoices input[value="2"]');
    assert.equal(await page.locator('#blindQuestion img').count(),0);
    assert.ok(await page.isDisabled('#blindSave'));
    const draft=await save(page,'#blindDraft');
    assert.deepEqual(draft,{packet,reviewer:'tester01',labels:{[first]:2}});
    await page.click('#blindClose');
    await page.waitForFunction(()=>!document.querySelector('#blindQuestion').textContent);
    await page.setViewportSize({width:390,height:844});
    await page.click('#blindOpen');
    await page.setInputFiles('#blindFile',file(data));
    await page.setInputFiles('#blindRestore',file({...draft,packet:second}));
    await page.locator('#blindMessage').filter({hasText:'不匹配'}).waitFor();
    await page.setInputFiles('#blindRestore',file(draft));
    await page.locator('#blindQuestion').filter({hasText:'乙'}).waitFor();
    await page.check('#blindChoices input[value="0"]');
    await page.click('#blindPrev');
    assert.ok(await page.isChecked('#blindChoices input[value="2"]'));
    await page.click('#blindNext');
    assert.ok(await page.locator('#blindDesk').evaluate(el=>el.scrollWidth<=el.clientWidth+1));
    assert.deepEqual(await save(page,'#blindSave'),
      {packet,reviewer:'tester01',labels:{[first]:2,[second]:0}});
    await page.click('#blindClose');
    assert.deepEqual(errors,[]);
    assert.equal(requests,0);
    console.log('PASS local blind desk, draft, restore, export, mobile, 0 HTTP requests during scoring');
  }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
