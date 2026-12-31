'use strict';
const el = id => document.getElementById(id);
const value = id => el(id).value.trim();
const text = (id, content) => { el(id).textContent = content; };
const keyPattern = /^[a-z][a-z0-9._-]{0,63}$/;
const key = (id, label='') => {
  if (!keyPattern.test(value(id))) throw Error(label+'请用小写字母开头，标识只能包含小写英文、数字、点、横线或下划线，最多 64 位');
  return value(id);
};
const make = (tag, label, style) => {
  const node = document.createElement(tag);
  if (label) node.textContent = label;
  if (style) node.className = style;
  return node;
};
let noticeTimer;
function notify(message) {
  text('notice', message);
  el('notice').hidden = false;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { el('notice').hidden = true; }, 5000);
}
function listen(node, event, fn) {
  node.addEventListener(event, async e => {
    e.preventDefault();
    const button = e.submitter || (node.tagName === 'BUTTON' ? node : null);
    if (button && button.disabled) return;
    if (button) button.disabled = true;
    try { await fn(e); } catch (error) { notify(error.message); }
    finally { if (button) button.disabled = false; }
  });
}
function action(label, fn, style) {
  const item = make('button', label, style);
  item.type = 'button';
  listen(item, 'click', fn);
  return item;
}
let token, me, current, conversation, running, revision;
let apps = [];
let editedDeployment;
async function api(path, method = 'GET', payload, extra = {}, stream = false) {
  const headers = {Authorization: 'Bearer ' + token, ...extra};
  if (payload && !(payload instanceof FormData)) headers['Content-Type'] = 'application/json';
  const res = await fetch(path, {method, headers, body: payload instanceof FormData ? payload : JSON.stringify(payload),
    cache: 'no-store', redirect: 'error'});
  if (!res.ok) {
    const problem = await res.json().catch(() => ({}));
    const error = Error((problem.message || '请求失败') + ' · ' + res.status +
      (problem.traceId ? ' / ' + problem.traceId.slice(0,8) : ''));
    throw Object.assign(error,{code:problem.code,status:res.status});
  }
  if (res.status === 204) return null;
  return stream ? res : res.json();
}
function show(id) {
  if (id !== 'quality') qualityCenter.leave();
  if (id !== 'permissions') clearIssued();
  document.querySelectorAll('main>section').forEach(section => { section.hidden = section.id !== id; });
  document.querySelectorAll('nav button').forEach(b => b.classList.toggle('selected', b.dataset.go === id));
  workbench.show(id);
  window.scrollTo(0, 0);
}
async function refresh() {
  let cursor = '';
  const pages = [];
  do {
    const page = await api('/v1/agents?limit=100&cursor=' + encodeURIComponent(cursor));
    pages.push(...page.items);
    cursor = page.nextCursor;
  } while (cursor);
  apps = pages;
}
function drawCards() {
  workbench.draw();
}
// Only the most recent navigation may replace the visible section.
let navigation = 0;
async function go(id, target) {
  if (running) throw Error('请先停止运行或等待本轮结束');
  if (id === 'edit') return edit();
  if (id === 'quality' && !me.admin) throw Error('需要管理权限');
  if (id === 'quality' && !el('edit').hidden && workbench.dirty()) throw Error('请先保存当前草稿再质检');
  const visit = ++navigation;
  if (id === 'quality') {
    show(id);
    return qualityCenter.open(visit, target);
  }
  if (id === 'reviews') await reviewDesk.load(visit);
  if (id === 'capabilities') await loadCapabilities();
  if (id === 'permissions') await loadPermissions();
  if (id === 'models') await loadModels();
  if (id === 'policies') await loadPolicies();
  if (id === 'kb') await loadKnowledge();
  if (id === 'memories') await loadMemory();
  if (id === 'governance') await loadGovernance();
  if (id === 'flows') await loadFlows();
  if (id === 'business') await loadBusiness();
  if (id === 'production') await loadProduction();
  if (id === 'evaluations') {
    const afterShow = await loadEvaluations(visit, target);
    if (visit === navigation) {
      show(id);
      await afterShow?.();
    }
    return;
  }
  if (id === 'home') {
    const [,drafts] = await Promise.all([refresh(),me.admin ? api('/admin/agents') : []]);
    if (visit !== navigation) return;
    workbench.home(drafts);
    drawCards();
  }
  if (visit === navigation) show(id);
}
document.querySelectorAll('[data-go]').forEach(b => listen(b,'click',() => go(b.dataset.go)));
listen(el('search'),'input',drawCards);
listen(el('login'),'submit',async () => {
  const credential = value('token');
  el('token').value = '';
  await enterWorkspace(credential);
});
async function enterWorkspace(credential) {
  token = credential;
  try {
    me = await api('/v1/me');
    await go(me.role==='REVIEWER'?'reviews':'home');
  } catch (e) {
    token = '';
    throw e;
  }
  el('nav').hidden = el('account').hidden = false;
  el('flowsNav').hidden=me.channel==='DELEGATED';
  el('flowTimer').hidden=me.role!=='OWNER';
  el('accessNav').hidden = me.role !== 'OWNER' && !me.delegable;
  text('who', me.project+' / '+me.user);
  workbench.enter();
  operationsDesk.enter();
  document.querySelectorAll('.admin').forEach(b => { b.hidden = !me.admin; });
  if(me.role==='REVIEWER'){
    el('nav').querySelectorAll('[data-go]').forEach(b=>{ b.hidden=b.dataset.go!=='reviews'; });
    el('nav').querySelectorAll('.navGroup').forEach(g=>{g.hidden=!g.querySelector('button:not([hidden])');});
    return;
  }
  if (location.pathname.startsWith('/apps/')) {
    const app = apps.find(a => '/apps/'+a.agentKey === location.pathname);
    if (app) openApp(app); else notify('该应用尚未发布或当前身份无权使用');
  }
}
listen(el('logout'),'click',async () => {
  guided.close();
  operationsDesk.stop();
  try {
    if (me?.channel==='CONSOLE') await api('/v1/console/logout','POST',{});
  } finally {
    token = '';
    location.replace('/');
  }
});
window.addEventListener('pagehide',()=>{guided.close();operationsDesk.stop();});

function switchMode() {
  const mode=value('mode');
  el('combo').hidden=mode!=='COMPOSED';
  el('bindings').hidden=!['AGENT','COMPOSED'].includes(mode);
  el('retrieval').hidden=mode!=='RAG' && !(mode==='COMPOSED' && el('useKnowledge').checked);
  el('memory').hidden=!['CHAT','COMPOSED'].includes(mode);
  el('historyBudget').hidden=el('memory').hidden || Number(value('historyTurns'))===0;
  el('historyChars').disabled=el('historyBudget').hidden;
  el('memoryChoice').hidden=el('memoryRef').disabled=el('historyBudget').hidden;
  el('historyTurns').disabled=el('memory').hidden;
  el('toolCalls').disabled=el('bindings').hidden;
  el('topK').disabled=el('retrieval').hidden;
}
listen(el('useKnowledge'),'change',switchMode);
listen(el('mode'),'change',switchMode);
listen(el('skillRef'),'change',()=>{el('skill').disabled=!!value('skillRef');});
listen(el('historyTurns'),'input',switchMode);
listen(el('new'),'click',() => edit());
async function edit(id, starter) {
  if (!workbench.canReplace()) return;
  const visit = ++navigation;
  const source = starter?.source;
  if(source && me.role!=='OWNER')throw Error('仅项目所有者可复制草稿和调用策略');
  const path = '/admin/agents/'+(source||id);
  const [drafts,tools,draft,versions,policies,skills,plans,memories,fields,policy]=await Promise.all([
    api('/admin/agents'),api('/admin/tools'),(source||id) && api(path),id && api(path+'/releases?limit=26'),
    api('/admin/policies'),api('/admin/skills'),api('/admin/retrieval'),api('/admin/memory'),
    api('/admin/tools/parameters'),(source||id) && api(path+'/tool-policy'),loadIndexes()]);
  const form=el('settings');
  if (visit !== navigation) return;
  form.reset();
  editedDeployment=source?0:(draft?.deploymentVersion??0);
  releaseChecks.setup('releaseCheck',source?null:draft);
  approvalFlow.clear('studioApproval');
  optionList('skillRef',[['','不绑定 · 使用内联规范'],...skills.filter(r=>r.enabled).map(r=>[refOf(r),r.config.name+' · '+refOf(r)])],draft?.spec.skillRef||'');
  el('skill').disabled=!!draft?.spec.skillRef;
  planOptions('retrievalRef',plans,draft?.spec.retrievalRef||'');
  optionList('memoryRef',[['','默认 · 最近完整问答'],...memories.filter(r=>r.enabled).map(r=>[refOf(r),r.config.name+' · '+refOf(r)])],draft?.spec.memoryRef||'');
  optionList('policyRef',[['','默认 · 单次调用'],...policies.filter(r=>r.enabled).map(r=>[refOf(r),r.config.name+' · '+refOf(r)])],draft?.spec.policyRef||'');
  optionList('modelRef',[['','部署默认对话模型'],...modelOptions('CHAT')],draft?.spec.modelRef || '');
  el('kbNames').replaceChildren(...indexes.map(i=>new Option(i.kb,i.kb)));
  el('useKnowledge').checked=!!draft?.spec.knowledgeBase;
  revision = source?0:(draft?.revision || 0);
  text('draftTitle',id ? '编辑 Agent' : '新建 Agent');
  text('revision',revision ? '草稿 v'+revision : '尚未保存');
  el('key').value = id || '';
  el('key').readOnly = !!id;
  el('drafts').replaceChildren(...drafts.map(d => action(d.name+' · '+d.agentKey,() => edit(d.agentKey))));
  if (draft) {
    el('historyChars').value=draft.spec.limits?.historyChars ?? 12000;
    el('toolCalls').value=draft.spec.limits?.toolCalls ?? 4;
    for (const field of ['name','description','mode','instructions','knowledgeBase','topK','skill',
      'timeoutSeconds','historyTurns','inputNames']) el(field).value = draft.spec[field] ?? '';
  }
  el('tools').replaceChildren();
  const choices = new Set([...tools,...(draft?.spec.tools ?? [])]);
  for (const name of choices) {
    const label = make('label',tools.includes(name) ? name : name+' · 已移除，请核对后取消选择');
    const check = make('input');
    check.type = 'checkbox';
    check.value = name;
    check.checked = !!draft?.spec.tools.includes(name);
    label.prepend(check);
    check.className='toolEnabled';
    const required=make('input');
    required.type='checkbox';
    required.value=name;
    required.checked=!!draft?.spec.requiredTools?.includes(name);
    required.disabled=!check.checked;
    required.className='toolRequired';
    check.onchange=()=>{ required.disabled=!check.checked; if (!check.checked) required.checked=false; toolRules.pick(name,check.checked); };
    const gate=make('label','必调');
    gate.prepend(required);
    const line=make('div','','row');
    line.append(label,gate);
    el('tools').append(line);
  }
  switchMode();
  outputSettings.load(draft?.spec.apiOutput);
  toolRules.init(fields,policy,draft,!!source);
  studio.load(draft?.spec, skills, source?null:draft?.activeId,drafts);
  el('history').replaceChildren();
  if (versions?.length) el('history').append(make('h3','发布记录'));
  function appendReleases(page){
    for (const item of page.slice(0,25)) {
    const row = make('div','','row');
    row.append(make('span','v'+item.revision+' · '+new Date(item.createdAt).toLocaleString()));
    row.append(item.id === draft.activeId ? make('strong','线上版本') : !item.rollbackAllowed ? make('small','仅记录') : action('切换至此版',async () => {
      if (!confirm('确认切换线上版本？当前草稿会保留。')) return;
      await api(path+'/rollback','POST',{releaseId:item.id,expectedDeploymentVersion:draft.deploymentVersion});
      await edit(id);
      notify('已切换线上版本');
    }));
      el('history').append(row);
    }
    if(page.length>25){
      const more=action('更早的发布记录',async()=>{
        const next=await api(path+'/releases?limit=26&beforeRevision='+page[24].revision);
        if(more.isConnected){more.remove();appendReleases(next);}
      });
      el('history').append(more);
    }
  }
  if(versions)appendReleases(versions);
  workbench.prepare(draft,source?null:starter);
  if(source){
    text('draftTitle','从草稿复制 · '+source);
    el('key').value='agent-'+crypto.randomUUID().slice(0,8);
    el('name').value=draft.spec.name.slice(0,74)+' · 副本';
    el('name').dispatchEvent(new Event('input',{bubbles:true}));
    notify('已带入当前草稿和调用策略。请核对后另存，审批记录与发布历史不会复制。');
  }
  show('edit');
}
function readAgentSpec() {
  const mode = value('mode');
  const spec = {name:value('name'),description:value('description'),mode,instructions:value('instructions'),
    apiOutput:outputSettings.read(),
    skillRef:value('skillRef')||null,skill:value('skillRef')?'':value('skill'),inputNames:value('inputNames').split(/[,，\s]+/).filter(Boolean),
    modelRef:value('modelRef')||null,policyRef:value('policyRef')||null,
    memoryRef:el('memoryRef').disabled ? null:value('memoryRef')||null,
    retrievalRef:el('retrieval').hidden ? null:value('retrievalRef')||null,
    knowledgeBase:el('retrieval').hidden ? null:key('knowledgeBase','知识库标识有误。'),
    tools:el('bindings').hidden ? [] : [...el('tools').querySelectorAll('.toolEnabled:checked')].map(box=>box.value),
    requiredTools:el('bindings').hidden ? [] : [...el('tools').querySelectorAll('.toolRequired:checked')].map(box=>box.value),
    limits:{historyChars:el('historyChars').disabled?12000:+value('historyChars'),
      toolCalls:el('toolCalls').disabled?4:+value('toolCalls')},
    topK:el('topK').disabled?3:+value('topK'),
    historyTurns:el('historyTurns').disabled?0:+value('historyTurns'),timeoutSeconds:+value('timeoutSeconds')};
  if (spec.requiredTools.length>spec.limits.toolCalls) throw Error('必调工具数量不能超过本轮工具调用上限');
  const advanced=studio.read();
  if(advanced)spec.studio=advanced;
  return spec;
}
listen(el('settings'),'submit',async e => {
  const visit=navigation;
  onboarding.clearIssue();
  try {
    await saveAgent(e);
  } catch(error) {
    if(visit===navigation&&!el('edit').hidden)onboarding.repair(error);
    else throw error;
  }
});
async function saveAgent(e) {
  const id=key('key'),spec=readAgentSpec();
  const path = '/admin/agents/'+id;
  const currentVisit = navigation;
  const policyChange=toolRules.prepare();
  const expectedDeploymentVersion=editedDeployment;
  const unlock = workbench.lock();
  try {
    const draft=await toolRules.save(id,{expectedRevision:revision,spec},policyChange);
    if(currentVisit!==navigation)return;
    revision=draft.revision;
    el('key').readOnly=true;
    text('revision','草稿 v'+revision);
    workbench.saved();
    if(e.submitter?.value!=='publish'){
      // Keep the sample across this one save only. Never copy it to another draft or session.
      const owner=me, message=el('testMessage').value, inputs=el('testInputs').value;
      const expanded=el('debugParams').open;
      await edit(id);
      if(currentVisit+1!==navigation||owner!==me||value('key')!==id||revision!==draft.revision)return;
      el('testMessage').value=message;
      el('testInputs').value=inputs;
      el('debugParams').open=expanded;
      notify('草稿已保存');return;
    }
    if(draft.requiresCanary&&draft.activeId){
      await go('production');
      el('rollKey').value=id;
      el('rollKey').dispatchEvent(new Event('change'));
      notify('草稿已保存，请复核灰度参数并发起灰度');return;
    }
    if(draft.requiresEvaluation&&!el('releaseCheck').querySelector('input'))releaseChecks.setup('releaseCheck',draft);
    try{
      await api(path+'/publish','POST',{revision,expectedDeploymentVersion,evidence:releaseChecks.evidence('releaseCheck')});
    }catch(err){
      if(await qualityCenter.blocked(err,id,currentVisit))return;
      throw Error('草稿已保存，发布失败。'+err.message);
    }
    if(currentVisit!==navigation)return;
    await go('home');
    notify('已发布 '+spec.name+' v'+revision);
  } finally { unlock(); }
}
listen(el('ingest'),'submit',async () => {
  const kb = key('kbKey');
  const path = '/admin/knowledge-bases/'+kb+'/documents/'+key('docKey');
  text('indexed','');
  const doc = await api(path,'PUT',{title:value('docTitle'),text:value('docText'),embeddingRef:value('embeddingRef')||null});
  text('indexed','索引 v'+doc.revision+' · '+doc.chunks+' 个片段');
  el('lookup').value = kb;
  await Promise.all([loadIndexes(),loadDocuments()]);
});
listen(el('retrieve'),'submit',async () => {
  el('hits').replaceChildren();
  const result = await api('/v1/knowledge-bases/'+key('lookup')+'/search','POST',{query:value('query'),topK:Number(value('testK')),retrievalRef:value('testPlan')||null});
  el('hits').append(make('small',result.indexVersion+' · '+result.items.length+' 个命中片段 · '+traceLabel(result.trace)));
  for (const item of result.items) el('hits').append(make('h3',item.kb+'/'+item.documentKey+' · '+item.title+' · '+item.locator),make('p',item.excerpt));
});

function openApp(app) {
  ++navigation;
  approvalFlow.clear('chatApproval');
  current = app;
  conversation = undefined;
  resetMemoryReport();
  openPersonal(app);
  text('agent',app.name);
  text('address',app.mode+' / '+app.agentKey+
    (app.requiredToolCount>0?' · 每轮必调 '+app.requiredToolCount+' 项，成功返回后才能交付回答':''));
  text('progress','');
  el('thread').replaceChildren(make('p',app.description || '可以开始提问了。'));
  el('compose').reset();
  el('fields').replaceChildren();
  for (const name of app.inputNames) {
    const label = make('label',name==='workOrderId'?'工单号 · workOrderId':name);
    const field = make('input');
    if (app.requiredInputs?.includes(name)) {
      label.append(' · 必填');
      field.required = true;
      field.pattern = '[a-zA-Z0-9._\\-]{1,128}';
      field.title = '请填写 1–128 位字母、数字、点、横线或下划线';
      field.maxLength = 128;
    } else field.maxLength = 512;
    field.dataset.param = name;
    label.append(field);
    el('fields').append(label);
  }
  show('chat');
}
listen(el('fresh'),'click',() => openApp(current));
listen(el('cancel'),'click',async () => {
  await api('/v1/runs/'+running+'/cancel','POST');
  text('progress','已请求停止');
});
async function viewSource(id) {
  const source = await api('/v1/sources/'+id);
  text('sourceTitle',source.title+' · '+source.locator+' · '+source.indexVersion);
  text('excerpt',source.excerpt);
  el('source').showModal();
}
// Keep structured output and code intact. Render a small subset of emphasis
// with text nodes only. The provider never controls HTML, links or attributes.
function displayAnswer(bubble,answer){
  bubble.textContent=answer;
  if(!answer.includes('**')||/^\s*(?:\[|\{)/.test(answer)||answer.includes('```'))return;
  const body=document.createDocumentFragment();
  let start=0;
  for(const match of answer.matchAll(/\*\*([^*\n]{1,100})\*\*/g)){
    body.append(answer.slice(start,match.index),make('strong',match[1]));
    start=match.index+match[0].length;
  }
  body.append(answer.slice(start));
  bubble.replaceChildren(body);
}
// The final trace and source controls can arrive after the last answer delta.
// Keep the newest bubble above the sticky composer unless the reader scrolled back.
function followAnswer(bubble) {
  let lastY = window.scrollY;
  let paused = false;
  return () => {
    if (el('chat').hidden || bubble !== el('thread').lastElementChild) return;
    const y = window.scrollY;
    if (y + innerHeight >= document.documentElement.scrollHeight - 2) paused = false;
    else if (y < lastY - 2) paused = true;
    lastY = y;
    if (paused) return;
    const edge = Math.min(innerHeight, el('compose').getBoundingClientRect().top);
    const overlap = bubble.getBoundingClientRect().bottom + 8 - edge;
    if (overlap > 0) {
      window.scrollBy(0, Math.ceil(overlap));
      lastY = window.scrollY;
    }
  };
}
function receive(path, bubble, timeline, thinking, follow) {
  return readRunEvents(path, event => {
    thinking.observe(event);
    const label = timeline.observe(event);
    if (label) text('progress', label);
    if (event.type === 'answer.delta') {
      bubble.textContent += event.text;
      follow();
    }
  }, undefined, () => text('progress', '正在恢复事件流'));
}
el('message').addEventListener('keydown',e => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    if (!running) el('compose').requestSubmit(el('send'));
  }
});
listen(el('compose'),'submit',async () => {
  if (running || !value('message')) return;
  const fields = [...el('fields').querySelectorAll('input')].filter(f => f.value.trim());
  const inputs = Object.fromEntries(fields.filter(f=>f.required||f.value.trim()).map(f => [f.dataset.param,f.value.trim()]));
  const body = {message:value('message'),conversationId:conversation,inputs};
  el('fresh').disabled = el('message').disabled = true;
  el('send').hidden = true;
  running = 'starting';
  el('clearMemory').disabled = true;
  text('progress','提交中…');
  const bubble = make('div','','bubble');
  let timeline,thinking;
  try {
    const run = await approvalFlow.start('chatApproval',current.agentKey,body);
    if(!run){
      const request=el('chatApproval');
      text('progress',request.hidden?'未提交':'请查看调用申请');
      if(!request.hidden)request.scrollIntoView({block:'nearest'});
      return;
    }
    running = run.runId;
    el('cancel').hidden = false;
    conversation = run.conversationId;
    rememberRun(run);
    el('runTrace').hidden=true;
    onboarding.runVisible(false);
    el('message').value = '';
    timeline=runProgress(run);
    thinking=modelThinking();
    el('thread').append(make('div',body.message,'bubble mine'),timeline.panel,thinking.panel,bubble);
    const follow = followAnswer(bubble);
    follow();
    const result = await receive('/v1/runs/'+running,bubble,timeline,thinking,follow);
    thinking.finish(result);
    timeline.finish(result,follow);
    if(result.status==='completed' && reportedRun===run)offerMemory(run,body.message);
    if(result.answer)displayAnswer(bubble,result.answer);
    else bubble.textContent=result.error?.message||'已停止运行';
    (result.citations || []).forEach((c,i) => {
      bubble.append(make('br'),action('['+(i+1)+'] '+c.title+' · '+c.locator,() => viewSource(c.sourceId)));
    });
    refreshMemoryReport(run);
    el('runTrace').hidden=timeline.panel.hidden;
    onboarding.runVisible(!timeline.panel.hidden);
    if(!timeline.panel.hidden&&['AGENT','COMPOSED'].includes(current.mode))loadRunOutputs(bubble,run.runId).then(follow).catch(e=>notify(e.message));
    text('progress',result.status+' · '+(result.error?.traceId || running));
    follow();
  } catch (e) {
    thinking?.finish({status:'unknown'});
    timeline?.interrupted();
    bubble.textContent = '本轮未取得最终结果';
    text('progress',running === 'starting' ? '提交未确认' : '运行 ID '+running);
    throw e;
  } finally {
    running = null;
    el('clearMemory').disabled=false;
    el('cancel').hidden = true;
    el('fresh').disabled = el('send').hidden = el('message').disabled = false;
  }
});
