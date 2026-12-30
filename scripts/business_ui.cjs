// Disposable lab with a published agent, knowledge base, vector profile and dispatch history.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto');

(async()=>{
  const browser=await chromium.launch({headless:true,executablePath:process.env.CW_CHROME});
  const p=await browser.newPage({viewport:{width:1366,height:860}});
  p.setDefaultTimeout(10000);
  const errors=[];
  p.on('pageerror',e=>errors.push(e.name));
  p.on('dialog',d=>d.accept());
  const fits=async()=>assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  const id='ui-'+randomUUID().slice(0,8);
  try{
    await p.goto('http://127.0.0.1:8186');
    await p.fill('#token',process.env.CW_ADMIN_TOKEN);
    await p.click('#login button');
    await p.click('nav [data-go=business]');
    await p.waitForSelector('#dispatchList article');
    await p.fill('#recipeKey',id);
    await p.click('#saveRecipe button');
    await p.locator('#recipeList span').filter({hasText:id+'@1'}).waitFor();
    await fits();
    await p.selectOption('#recipe','HANDOVER');
    await p.fill('#recipeTarget',id);
    await p.fill('#recipeName','值班条线');
    await p.fill('#recipeLine','值班');
    await p.click('#createAssistant button');
    await p.waitForSelector('#settings:visible');
    assert.equal(await p.inputValue('#name'),'值班条线');
    assert.equal(await p.inputValue('#key'),id);
    await p.click('nav [data-go=memories]');
    await p.selectOption('#archiveMode','HYBRID');
    await p.waitForSelector('#archiveModel:visible');
    await p.selectOption('#archiveModel',{index:1});
    await p.fill('#memoryKey',id);
    await p.fill('#memoryName','语义回看');
    await p.check('#archiveFallback');
    await p.fill('#archiveThreshold','0.46');
    await p.click('#memoryForm button[type=submit],#memoryForm button.primary');
    await p.locator('#memoryList button').filter({hasText:id}).waitFor();
    await p.click('#flowsNav');
    await p.click('#flowDesign');
    await p.click('#flowSample');
    await p.locator('[data-node=n3] b').click();
    await p.locator('#flowInspector select').filter({has:p.locator('option[value=DISPATCH_TICKET]')}).selectOption('DISPATCH_TICKET');
    await p.fill('[data-prop=target]','WO-126');
    await p.fill('[data-prop=version]','3');
    assert.equal(await p.inputValue('[data-prop=next]'),'END');
    await p.setViewportSize({width:390,height:844});
    await p.click('#toggleNav');
    await p.click('nav [data-go=business]');
    await p.waitForSelector('#heatForm:visible');
    await fits();
    await p.click('#toggleNav');
    await p.click('nav [data-go=memories]');
    await p.locator('#memoryList button').filter({hasText:id}).click();
    assert.equal(await p.inputValue('#archiveMode'),'HYBRID');
    assert.ok(await p.isChecked('#archiveFallback'));
    assert.equal(await p.inputValue('#archiveThreshold'),'0.46');
    await fits();
    assert.deepEqual(errors,[]);
    console.log('PASS templates, create draft, archive plan and reload, terminal dispatch, ledger, desktop/mobile');
  }catch(error){
    console.error('notice',await p.textContent('#notice'));
    throw error;
  }finally{
    await browser.close();
  }
})().catch(e=>{console.error(e);process.exitCode=1;});
