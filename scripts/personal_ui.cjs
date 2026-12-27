const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto');
(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  const p=await browser.newPage({viewport:{width:1366,height:860}});
  const errors=[];
  p.on('pageerror',e=>errors.push(e.message));
  p.on('dialog',d=>d.accept());
  p.setDefaultTimeout(12000);
  const fits=async()=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  const login=async(path,token)=>{
    await p.goto('http://127.0.0.1:8186'+path);
    await p.fill('#token',token);
    await p.click('#login button');
  };
  const send=async question=>{
    await p.fill('#message',question);
    await p.click('#send');
    await p.waitForSelector('#send:visible');
    await p.waitForSelector('#pinForm:visible');
  };
  try{
    await login('/',process.env.CW_ADMIN_TOKEN);
    if(!process.argv.includes('--memory-only')){
      await p.click('nav [data-go=business]');
      await p.locator('#dispatchList article button').first().click();
      await p.locator('#dispatchList article div small').first().waitFor();
    }
    await p.click('nav [data-go=memories]');
    const id='pin-'+randomUUID().slice(0,8);
    await p.fill('#memoryKey',id);
    await p.fill('#memoryName','本人确认');
    await p.check('#personalEnabled');
    await p.fill('#pinCapacity','12');
    await p.check('#pinPreferences');
    await p.fill('#pinTerms','2');
    await p.fill('#pinReview','3');
    await p.click('#memoryForm button[type=submit], #memoryForm button.primary');
    await p.locator('#memoryList button').filter({hasText:id}).click();
    assert.equal(await p.inputValue('#pinCapacity'),'12');
    assert.ok(await p.isChecked('#pinPreferences'));
    assert.equal(await p.inputValue('#pinTerms'),'2');
    assert.equal(await p.inputValue('#pinReview'),'3');
    await fits();

    await login('/apps/'+process.env.CW_PERSONAL_AGENT,process.env.CW_PERSONAL_USER);
    await p.click('#pinSummary');
    await send('偏好 CWM901');
    await p.fill('#pinSlot','format');
    await p.selectOption('#pinKind','PREFERENCE');
    await p.check('#pinConsent');
    await p.click('#pinForm button');
    await p.waitForSelector('#pinList article');
    await p.click('#fresh');
    await p.waitForSelector('#pinList article');
    await send('MEMORY_READ');
    assert.ok((await p.innerText('#thread')).includes('CWM901'));
    await p.setViewportSize({width:390,height:844});
    await fits();
    await p.getByRole('button',{name:'暂停使用'}).click();
    await p.getByText('已暂停 · 待本人核对').waitFor();
    await p.getByRole('button',{name:'原话仍然有效'}).click();
    await p.locator('#pinList strong').filter({hasText:'v3'}).waitFor();
    await p.locator('#pinList article button').filter({hasText:'移除'}).click();
    await p.locator('#pinSummary').filter({hasText:'0 / 2'}).waitFor();
    await p.click('#fresh');
    await send('MEMORY_READ');
    assert.ok((await p.innerText('#thread')).includes('NONE'));
    assert.deepEqual(errors,[]);
    console.log('PASS desktop + mobile, profile roundtrip, personal consent, recall, pause, confirm, remove');
  }catch(error){
    console.error('notice',await p.textContent('#notice'),errors);
    throw error;
  }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
