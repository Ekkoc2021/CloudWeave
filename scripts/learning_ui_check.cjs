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
    assert.equal(await page.locator('[id]').evaluateAll(nodes=>new Set(nodes.map(n=>n.id)).size===nodes.length),true);
    assert.equal(await by('heatSummaryChars').getAttribute('max'),'480');
    assert.equal(await by('summaryChars').getAttribute('max'),'1600');
    await by('token').fill(process.env.CW_ADMIN_TOKEN);
    await page.click('#login button');
    await page.click('nav [data-go=edit]');
    await openDraft('learncompact');
    assert.ok(await by('learnEnabled').isChecked());
    assert.ok(await by('compactSkills').isChecked());
    assert.equal(await by('learnRuns').inputValue(),'2');
    assert.equal(await by('learnCalls').inputValue(),'3');
    assert.equal(await by('routeBatch').inputValue(),'4');
    await by('expandAll').click();
    await by('readExperience').click();
    await page.waitForFunction(()=>document.querySelector('#experienceList').textContent.includes('已发布'));
    assert.match(await by('experienceList').innerText(),/current_date/);
    assert.equal(await by('learnCases').inputValue(),'4');
    assert.equal(await by('learnPercent').inputValue(),'90');
    assert.equal(await by('learnReviewers').inputValue(),'2');
    await by('experienceList').getByText('逐题查看').click();
    await page.waitForFunction(()=>document.querySelectorAll('#experienceList ol li').length===10);
    await by('warmPublished').click();
    await page.waitForFunction(()=>document.querySelector('#warmResult').textContent.includes('4 个候选'));
    await fits();
    await page.setViewportSize({width:390,height:840});await fits();
    await page.click('#toggleNav');
    await page.click('nav [data-go=governance]');
    await by('readTails').locator('..').locator('summary').click();
    await by('readTails').click();
    await page.waitForFunction(()=>document.querySelector('#tailRows').textContent.includes('计费'));
    await fits();
    await page.click('#toggleNav');
    await page.click('nav [data-go=capabilities]');
    await by('skillsTab').click();
    await by('skillBody').fill('说明：重复示例\n说明：重复示例\n不得派单');
    await by('previewCompact').click();
    await page.waitForFunction(()=>document.querySelector('#compactResult').textContent.includes('Token'));
    assert.equal((await by('compactResult').textContent()).split('重复示例').length,2);
    await fits();
    await page.click('#toggleNav');
    await page.click('nav [data-go=business]');
    await page.waitForFunction(()=>[...document.querySelector('#heatKb').options].some(o=>o.value.startsWith('summary-')));
    const kb=await by('heatKb').evaluate(e=>[...e.options].find(o=>o.value.startsWith('summary-')).value);
    await by('heatKb').selectOption(kb);
    await page.waitForFunction(()=>document.querySelector('#heatSummaryChars').value==='60');
    await page.waitForFunction(()=>document.querySelector('#hotList').textContent.includes('新修订'));
    const unchanged=await by('summaryChars').inputValue();
    await by('heatSummaryChars').fill('48');
    const submitted=page.waitForRequest(r=>r.method()==='PUT'&&r.url().endsWith('/admin/heat/'+kb));
    await by('heatForm').locator('button').first().click();
    const put=await submitted;
    assert.equal(put.postDataJSON().config.summaryChars,48);
    assert.equal((await put.response()).status(),204);
    assert.equal(await by('summaryChars').inputValue(),unchanged);
    assert.deepEqual(errors,[]);
    console.log('PASS learning, published binding, warm, tail panel, compaction preview, independent summary inputs, desktop/mobile');
  } catch(error) {
    console.error(errors, (await by('notice').textContent()).slice(0,140), await by('studioStatus').textContent());
    throw error;
  } finally {
    await browser.close();
  }
})().catch(error=>{console.error(error.message);process.exitCode=1;});
