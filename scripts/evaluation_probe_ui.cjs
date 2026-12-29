'use strict';
const assert=require('node:assert/strict');
const {chromium}=require('playwright');

async function main(){
  const url=process.env.CW_TEST_URL,token=process.env.CW_ADMIN_TOKEN;
  assert.ok(/^http:\/\/127\.0\.0\.1:\d+$/.test(url)&&token&&process.env.CW_SOAK==='isolated');
  const browser=await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  try{
    const page=await browser.newPage();
    const errors=[];
    page.on('pageerror',e=>errors.push(e.name));
    page.setDefaultTimeout(12000);
    await page.goto(url);
    await page.fill('#token',token);
    await page.click('#login button');
    await page.waitForSelector('#home');
    await page.click('[data-go=evaluations]');
    await page.click('[data-step=evProbes]');
    await page.waitForSelector('#evProbeKind option[value="SEMANTIC"]',{state:'attached'});
    await page.selectOption('#evProbeKind','SEMANTIC');
    await page.click('#evProbeExample');
    const example=JSON.parse(await page.inputValue('#evProbeInput'));
    assert.equal(example.contexts.length,3);
    // Explicit isolated fixture only. The helper always selects the local mock provider.
    if(process.argv.includes('--fixture')){
      const {execFileSync}=require('node:child_process');
      const both=await page.locator('#evProbeKind option[value="ATTRIBUTION"]').count();
      const code=`from evaluation_probe import replay, local_environment, Client, QUESTION, isolated_agent
port,tokens=local_environment()
print(isolated_agent("ui-probe",False))
if ${both}:
    print(replay(Client(port,tokens[0]),"wo-a",QUESTION,"已完结",[],"受理中","受理中")["job"]["id"])`;
      const [judge,job]=execFileSync('python',['-B','-c',code],{cwd:__dirname,encoding:'utf8'}).trim().split(/\s+/);
      await page.fill('#evProbeJudge',judge);
      for(const kind of both?['SEMANTIC','ATTRIBUTION']:['SEMANTIC']){
        await page.selectOption('#evProbeKind',kind);
        if(kind==='ATTRIBUTION')await page.fill('#evProbeJob',job);
        await page.check('#evProbeConsent');
        const response=page.waitForResponse(r=>r.url()===url+'/admin/evaluations/probes'&&r.request().method()==='POST');
        await page.click('#evProbeSubmit');
        const receipt=await (await response).json();
        assert.ok(receipt.id);
        await page.locator('#evProbeResult').filter({hasText:receipt.id}).locator('pre').first().waitFor();
        assert.match(await page.locator('#evProbeResult h3').innerText(),kind==='SEMANTIC'?/符合本项标准/:/需要复查/);
      }
    }
    // Reload the latest receipt without calling the model again.
    const first=page.locator('#evProbeRecent button').first();
    await first.click();
    await page.locator('#evProbeResult pre').first().waitFor();
    assert.ok((await page.locator('#evProbeResult').innerText()).includes('裁判版本'));
    await page.setViewportSize({width:390,height:830});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+2));
    await page.click('[data-step=evSuite]');
    await page.waitForSelector('#evProbeResult:empty',{state:'attached'});
    assert.deepEqual(errors,[]);
    console.log('PASS independent model settings, history, mobile result and clearing');
  }finally{await browser.close();}
}
main().catch(e=>{console.error(e.name,e.message.split('\n')[0].slice(0,150),e.stack.match(/evaluation_probe_ui.cjs:\d+/g));process.exitCode=1;});
