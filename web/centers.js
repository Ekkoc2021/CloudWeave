'use strict';
let modelRows = [], providers = [], indexes = [];
let modelRevision = 0;
const refOf = item => item.key+'@'+item.revision;
function optionList(id, options, chosen) {
  const field = el(id);
  field.replaceChildren(...options.map(([key,label])=>new Option(label,key)));
  if (chosen != null) {
    if (![...field.options].some(o => o.value === chosen)) {
      field.add(new Option(chosen+' · 不可用',chosen));
    }
    field.value = chosen;
  }
}
function modelOptions(kind) {
  return modelRows.filter(m=>m.config.kind===kind && m.enabled)
    .map(m=>[refOf(m),m.config.name+' · '+refOf(m)]);
}
function resourceList(id, rows, fn) {
  const current = rows.filter(m=>m.revision===m.head);
  el(id).replaceChildren(...current.map(m=>action(m.config.name+' · '+refOf(m)+(m.enabled?'':' · 停用'),()=>fn(m))));
  if (!current.length) el(id).append(make('p','暂未创建'));
}
function providerChoices(provider, model) {
  const chat = value('modelKind')==='CHAT';
  el('chatParams').hidden = !chat;
  el('maxTokens').required = chat;
  optionList('provider',providers.filter(p=>p.kind===value('modelKind')).map(p=>[p.alias,
    p.alias+(p.configured?'':' · 未配凭证')]),provider);
  providerModels(model);
}
function providerModels(chosen) {
  const provider = providers.find(p=>p.alias===value('provider'));
  optionList('providerModel',(provider?.allowedModels||[]).map(m=>[m,m]),chosen);
}
function editModel(item) {
  el('modelForm').reset();
  const cfg = item?.config;
  modelRevision = item?.head || 0;
  text('modelTitle',item ? '编辑模型 v'+item.revision : '新建模型');
  text('probeResult','');
  el('modelKey').value = item?.key || '';
  el('modelKey').readOnly = !!item;
  if (item) {
    el('modelActive').checked = item.enabled;
    el('modelName').value = cfg.name;
    el('modelKind').value = cfg.kind;
    el('temperature').value = cfg.temperature ?? '';
    el('maxTokens').value = cfg.maxTokens ?? 2048;
    el('modelTools').checked = cfg.tools;
    el('modelStreaming').checked = cfg.streaming;
    el('modelThinking').checked = !!cfg.thinking;
  }
  providerChoices(cfg?.provider,cfg?.model);
  syncThinking();
  el('modelHistory').replaceChildren();
  for (const row of modelRows.filter(m=>m.key===item?.key)) {
    const line = make('div','','row');
    line.append(make('span','v'+row.revision+' · '+row.config.model),action('载入',()=>editModel(row)));
    if (row.enabled) line.append(action('探测',async()=>{
      text('probeResult','正在探测…');
      try {
        const probe=await api('/admin/models/'+refOf(row)+'/probe','POST');
        text('probeResult',refOf(row)+' · '+probe.capability+' · '+probe.status+' · '+probe.elapsedMs+' ms');
      } catch (err) {text('probeResult',err.message);}
    }));
    el('modelHistory').append(line);
  }
}
async function loadModels(id) {
  [modelRows,providers]=await Promise.all([api('/admin/models'),api('/admin/models/providers')]);
  resourceList('modelList',modelRows,editModel);
  editModel(modelRows.find(m=>m.key===id));
}
function syncThinking(){
  const ready=value('modelKind')==='CHAT'&&el('modelStreaming').checked;
  el('modelThinking').disabled=!ready;
  if(!ready)el('modelThinking').checked=false;
}
listen(el('modelStreaming'),'change',syncThinking);
listen(el('modelKind'),'change',()=>{providerChoices();syncThinking();});
listen(el('provider'),'change',()=>providerModels());
listen(el('newModel'),'click',()=>editModel());
listen(el('modelForm'),'submit',async()=>{
  const id=key('modelKey'), kind=value('modelKind'), chat=kind==='CHAT';
  const config={name:value('modelName'),kind,provider:value('provider'),model:value('providerModel'),
    temperature:chat && value('temperature')!==''? Number(value('temperature')):null,
    maxTokens:chat?Number(value('maxTokens')):null, tools:chat&&el('modelTools').checked,
    streaming:chat&&el('modelStreaming').checked,thinking:chat&&el('modelThinking').checked};
  const enabled=el('modelActive').checked;
  if(!enabled&&!confirm('确认停用所有历史版本？引用这些版本的应用将不可用。'))return;
  await api('/admin/models/'+id,'PUT',{expectedRevision:modelRevision,config,enabled});
  await loadModels(id);
  notify('模型版本已保存');
});
async function loadIndexes() {
  [modelRows,indexes]=await Promise.all([api('/admin/models'),api('/admin/knowledge-bases')]);
  syncIndex();
}
function syncIndex() {
  const existing=indexes.find(i=>i.kb===value('kbKey'));
  optionList('embeddingRef',[['','部署默认向量模型'],...modelOptions('EMBEDDING')],existing?.embeddingRef||'');
  el('embeddingRef').disabled=!!existing;
}
el('kbKey').addEventListener('input',syncIndex);
let policyRows=[], policyRevision=0;
const numericPolicy=['attempts','threshold','cooldownSeconds','backoffMs','maxWaitMs'];
function previewPolicy() {
  const total=(1+['backup1','backup2'].filter(id=>value(id)).length)*Number(value('attempts'));
  text('policyPreview','单次模型决策最多 '+total+' 次请求。实际次数受应用截止时间和熔断状态约束。'+
    (Number(value('threshold'))?'冷却后只允许一个请求试探恢复。':'当前不启用熔断。'));
}
function editPolicy(item) {
  el('policyForm').reset();
  const cfg=item?.config;
  policyRevision=item?.head||0;
  text('policyTitle',item ? '编辑策略 v'+item.revision:'新建策略');
  el('policyKey').readOnly=!!item;
  el('policyKey').value=item?.key||'';
  if (item) {
    el('policyActive').checked=item.enabled;
    el('policyName').value=cfg.name;
    for (const name of numericPolicy) el(name).value=cfg[name];
    for (const box of el('retryOn').querySelectorAll('input')) box.checked=cfg.retryOn.includes(box.value);
    el('keywordFallback').checked=cfg.keywordFallback;
  }
  ['backup1','backup2'].forEach((id,i)=>optionList(id,[['','不切换'],...modelOptions('CHAT')],cfg?.fallbacks[i]||''));
  el('policyHistory').replaceChildren();
  for (const row of policyRows.filter(r=>r.key===item?.key)) {
    const line=make('div','','row');
    line.append(make('span',refOf(row)+' · '+new Date(row.createdAt).toLocaleString()),action('载入',()=>editPolicy(row)));
    el('policyHistory').append(line);
  }
  previewPolicy();
}
async function diagnostics(){
  const run=value('filterRun');
  const [circuits,entries]=await Promise.all([api('/admin/policies/circuits'),api('/admin/policies/attempts'+
    (run?'?runId='+encodeURIComponent(run):''))]);
  el('circuits').replaceChildren(...circuits.map(c=>make('p',[c.policy,c.provider,c.model,'连续失败 '+c.failures,
    c.probing?'恢复探测中':c.openUntil?'下次探测 '+new Date(c.openUntil).toLocaleString():'未熔断'].join(' · '))));
  if(!circuits.length)text('circuits','当前无连续失败');
  el('attemptLog').replaceChildren(...entries.map(e=>make('p',[
    new Date(e.at).toLocaleString(),e.agent,e.policy,e.model,'#'+e.attempt,e.outcome,e.durationMs+' ms',e.runId].join(' · '))));
  if(!entries.length)text('attemptLog','暂无策略执行记录');
}
async function loadPolicies(id) {
  [policyRows,modelRows]=await Promise.all([api('/admin/policies'),api('/admin/models')]);
  resourceList('policyList',policyRows,editPolicy);
  editPolicy(policyRows.find(r=>r.key===id));
  el('filterRun').value='';
  await diagnostics();
}
listen(el('refreshDiagnostics'),'click',diagnostics);
listen(el('newPolicy'),'click',()=>editPolicy());
el('policyForm').addEventListener('input',previewPolicy);
listen(el('policyForm'),'submit',async()=>{
  const id=key('policyKey');
  const config={name:value('policyName'),keywordFallback:el('keywordFallback').checked,
    fallbacks:[value('backup1'),value('backup2')].filter(Boolean),
    retryOn:[...el('retryOn').querySelectorAll(':checked')].map(b=>b.value)};
  for(const f of numericPolicy)config[f]=Number(value(f));
  const enabled=el('policyActive').checked;
  if(!enabled&&!confirm('停用所有历史版本？引用这些版本的运行将被阻止。'))return;
  await api('/admin/policies/'+id,'PUT',{expectedRevision:policyRevision,enabled,config});
  await loadPolicies(id);
  notify('策略版本已保存');
});

// Keep credential fields ephemeral. Never pass existing keys through JSON, storage or markup.
(() => {
  const endpoint = '/admin/models/capacity/pool';
  const editor = el('poolEditor'), rows = el('poolRows');
  let snapshot, session;
  function clear() {
    editor.hidden = true;
    rows.replaceChildren();
    el('poolCaps').replaceChildren();
    text('poolStatus', '');
    snapshot = session = undefined;
  }
  function append(slot) {
    const row = make('fieldset', '', 'grid');
    function field(label, name, control) {
      const wrap = make('label', label);
      control.name = name;
      wrap.append(control);
      row.append(wrap);
      return control;
    }
    const id = field('凭证标识', 'id', make('input'));
    id.required = true;
    id.pattern = '[a-z][a-z0-9._\\-]{0,63}';
    id.value = slot?.id || '';
    id.readOnly = !!slot;
    const group = field('配额组', 'group', make('select'));
    snapshot.groups.forEach(g => group.add(new Option(g.provider + ' / ' + g.id, g.id)));
    if (slot) group.value = slot.group;
    group.required = true;
    const weight = field('权重', 'weight', make('input'));
    Object.assign(weight, {type:'number', min:1, max:1000, value:slot?.weight || 100, required:true});
    const secret = field('API Key', 'secret', make('input'));
    Object.assign(secret, {type:'password', autocomplete:'new-password', maxLength:2048,
      required:!slot, placeholder:slot ? '留空保留，输入轮换' : '仅本次提交'});
    const enabled = field('启用', 'enabled', make('input'));
    enabled.type = 'checkbox';
    enabled.checked = slot?.enabled ?? true;
    const remove = make('button', '移除');
    remove.type = 'button';
    remove.onclick = () => row.remove();
    row.append(remove);
    rows.append(row);
  }
  function render(data, original) {
    clear();
    if (original !== token || !el('poolPanel').open) return;
    snapshot = data;
    session = original;
    text('poolStatus', data.groups.length ? '当前修订 ' + data.revision : '该项目尚未分配配额组，请先配置 cw.model-pools');
    if (!data.groups.length) return;
    editor.hidden = false;
    el('poolPolicy').value = data.strategy;
    data.groups.forEach(g => el('poolCaps').append(make('p',
      g.id + ' · 并发 ' + g.concurrent + ' · RPM ' + g.rpm + ' · TPM ' + g.tpm + ' · 在线预留 ' + g.onlineReserve)));
    data.entries.forEach(append);
  }
  el('poolPanel').addEventListener('toggle', () => { if (!el('poolPanel').open) clear(); });
  new MutationObserver(() => { if (el('models').hidden) clear(); })
    .observe(el('models'), {attributes:true, attributeFilter:['hidden']});
  listen(el('poolRead'), 'click', async () => {
    clear();
    const original = token;
    render(await api(endpoint), original);
  });
  listen(el('poolNew'), 'click', () => append());
  listen(editor, 'submit', async () => {
    if (!snapshot || session !== token) { clear(); throw Error('身份改变，请重新读取'); }
    const entries = Array.from(rows.children, row => {
      const f = row.elements;
      return {id:f.namedItem('id').value, group:f.namedItem('group').value,
        weight:Number(f.namedItem('weight').value), enabled:f.namedItem('enabled').checked, secret:f.namedItem('secret').value};
    });
    if (!entries.some(x => x.enabled) && !confirm('所有受管通道将停用，确认发布？')) return;
    const original = session;
    const body = {revision:snapshot.revision, strategy:value('poolPolicy'), entries};
    rows.querySelectorAll('input[type=password]').forEach(input => {input.value = '';});
    render(await api(endpoint, 'PUT', body), original);
    notify('已更新凭证池');
  });
})();
