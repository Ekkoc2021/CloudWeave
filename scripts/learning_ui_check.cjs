// Run after learning_check.py in an isolated lab.
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const root = 'http://127.0.0.1:8186';
(async () => {
  const browser = await chromium.launch({executablePath:process.env.CW_CHROME,headless:true});
  const page = await browser.newPage({viewport:{width:1366,height:900}});
  page.setDefaultTimeout(20000);
  const errors = [];
  page.on('pageerror',e=>errors.push(e.message));
  const by = id=>page.locator('#'+id);
  const fits = async()=>assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  const headers = {Authorization:'Bearer '+process.env.CW_ADMIN_TOKEN};
  async function openDraft(prefix) {
    const drafts = await (await page.request.get(root+'/admin/agents',{headers})).json();
    const key = drafts.find(d=>d.agentKey.startsWith(prefix+'-')).agentKey;
    await by('drafts').locator('button').filter({hasText:key}).first().click();
    await page.waitForFunction(id=>document.querySelector('#key').value===id,key);
    return key;
  }
  try {
    await page.goto(root);
    await by('token').fill(process.env.CW_ADMIN_TOKEN);
    await page.click('#login button');
    await page.click('nav [data-go=edit]');
    await openDraft('learncompact');
    assert.ok(await by('learnEnabled').isChecked());
    assert.ok(await by('compactSkills').isChecked());
    assert.equal(await by('learnRuns').inputValue(),'2');
    assert.equal(await by('learnCalls').inputValue(),'3');
    assert.equal(await by('routeBatch').inputValue(),'4');
    await by('readExperience').click();
    await page.waitForFunction(()=>document.querySelector('#experienceList').textContent.includes('已发布'));
    assert.match(await by('experienceList').innerText(),/current_date/);
    await by('warmPublished').click();
    await page.waitForFunction(()=>document.querySelector('#warmResult').textContent.includes('4 个候选'));
    await fits();
    await page.setViewportSize({width:390,height:840});await fits();
    await page.click('nav [data-go=governance]');
    await by('readTails').locator('..').locator('summary').click();
    await by('readTails').click();
    await page.waitForFunction(()=>document.querySelector('#tailRows').textContent.includes('计费'));
    await fits();
    await page.click('nav [data-go=capabilities]');
    await by('skillsTab').click();
    await by('skillBody').fill('说明：重复示例\n说明：重复示例\n不得派单');
    await by('previewCompact').click();
    await page.waitForFunction(()=>document.querySelector('#compactResult').textContent.includes('Token'));
    assert.equal((await by('compactResult').textContent()).split('重复示例').length,2);
    await fits();
    assert.deepEqual(errors,[]);
    console.log('PASS learning, published binding, warm, tail panel, compaction preview, desktop/mobile');
  } catch(error) {
    console.error(errors, (await by('notice').textContent()).slice(0,140), await by('studioStatus').textContent());
    throw error;
  } finally {
    await browser.close();
  }
})().catch(error=>{console.error(error.message);process.exitCode=1;});
