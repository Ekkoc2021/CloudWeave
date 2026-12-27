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
  }
  providerChoices(cfg?.provider,cfg?.model);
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
listen(el('modelKind'),'change',()=>providerChoices());
listen(el('provider'),'change',()=>providerModels());
listen(el('newModel'),'click',()=>editModel());
listen(el('modelForm'),'submit',async()=>{
  const id=key('modelKey'), kind=value('modelKind'), chat=kind==='CHAT';
  const config={name:value('modelName'),kind,provider:value('provider'),model:value('providerModel'),
    temperature:chat && value('temperature')!==''? Number(value('temperature')):null,
    maxTokens:chat?Number(value('maxTokens')):null, tools:chat&&el('modelTools').checked,
    streaming:chat&&el('modelStreaming').checked};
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
