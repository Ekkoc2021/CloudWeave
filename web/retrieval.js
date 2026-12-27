'use strict';

const kbApi = '/admin/knowledge-bases';
let retrievalRows = [], planRevision = 0;
function planOptions(id, plans, chosen) {
  optionList(id,[['','默认混合 · 单库'],...plans.filter(r=>r.enabled)
    .map(r=>[refOf(r),r.config.name+' · '+refOf(r)])],chosen);
}
function traceLabel(t) {
  const labels={UNKNOWN_ENTITY:'未识别必需实体', AMBIGUOUS_ENTITY:'出现多个实体', ENTITY_MISMATCH:'正文实体不符', IDENTIFIER:'型号或编号不符', MISSING_TOPIC:'缺少主题', UNKNOWN_TOPIC:'主题不在范围', COVERAGE:'覆盖率不足'};
  const reasons=Object.entries(t.rejected||{}).map(([code,count])=>(labels[code]||code)+' '+count);
  return [t.mode,t.elapsedMs+' ms','召回 '+t.recalled,'候选 '+t.candidates,'向量调用 '+t.embeddings,
    '重排调用 '+t.reranks, t.hot?'热点命中':'', ...t.fallbacks,...reasons].filter(Boolean).join(' · ');
}
function kbTab(tab) {
  for(const [button,panel] of [['contentTab','kbContent'],['planTab','kbPlans'],['jobsTab','kbJobs']]) {
    el(button).classList.toggle('selected',tab===panel);
    el(panel).hidden=tab!==panel;
  }
}
listen(el('contentTab'),'click',async()=>{kbTab('kbContent');await Promise.all([loadDocuments(),loadIndexes()]);});
listen(el('planTab'),'click',()=>kbTab('kbPlans'));
listen(el('jobsTab'),'click',async()=>{kbTab('kbJobs');await loadJobs();});
async function loadKnowledge() {
  await Promise.all([loadIndexes(), loadPlans(), loadDocuments()]);
  optionList('jobModel',[['','已建库沿用，首次建库使用默认'],...modelOptions('EMBEDDING')]);
  el('kbNames').replaceChildren(...indexes.map(i=>new Option(i.kb,i.kb)));
  kbTab('kbContent');
}
async function loadDocuments() {
  const docs=await api(kbApi+'/documents');
  const list=el('documents');
  list.replaceChildren();
  if (!docs.length) list.append(make('p','暂无资料'));
  for(const doc of docs) {
    const line=make('div','','row');
    const path=doc.kb+'/documents/'+doc.key;
    line.append(make('span',[doc.kb+'/'+doc.key,doc.title,'v'+doc.revision,doc.chunks+' 段'].join(' · ')),
      action('删除文档',async()=>{
        if(!confirm('删除 '+doc.title+' 的全部索引版本？相关引用和旧回答将不可用。'))return;
        await api(kbApi+'/'+path+'?revision='+doc.revision,'DELETE');
        el('hits').replaceChildren();
        await loadDocuments();
      }));
    list.append(line);
  }
}
listen(el('refreshDocs'),'click',loadDocuments);
const numericFields=['recallK','candidateK','vectorWeight','minSimilarity','minRerank','summaryChars','hotSeconds'];
function switchRetrievalMode(){
  const mode=value('retrievalMode');
  el('minSimilarity').disabled=mode==='KEYWORD';
  el('vectorWeight').disabled=!['HYBRID','RERANK'].includes(mode);
  el('minRerank').disabled=mode!=='RERANK';
  el('rerankFallback').disabled=mode!=='RERANK'||Number(value('minRerank'))>0;
  if(el('rerankFallback').disabled)el('rerankFallback').checked=false;
}
listen(el('minRerank'),'input',switchRetrievalMode);
listen(el('retrievalMode'),'change',switchRetrievalMode);
function entityRow(data={}){
  const group=make('fieldset','','stack');
  function field(label,tag,cls,hint,initial){
    const wrap=make('label',label),input=make(tag,'',cls);
    input.placeholder=hint;
    input.value=initial;
    wrap.append(input);
    group.append(wrap);
    return input;
  }
  field('维度名称','input','dimensionName','门店',data.name||'');
  const triggers=field('缺少实体时需拒答的触发词，用竖线分隔','input','dimensionTriggers',
    '门店|营业厅',(data.triggers||[]).join('|'));
  const required=make('input','','dimensionRequired');
  required.type='checkbox';
  required.checked=!!data.required;
  const label=make('label','所有问题都必须提供此维度');
  label.prepend(required);
  group.append(label);
  const toggle=()=>{triggers.disabled=required.checked;};
  required.addEventListener('change',toggle);
  toggle();
  const values=field('实体与别名','textarea','dimensionValues','北城|北区店\n西城|西区店',
    (data.values||[]).map(row=>row.join('|')).join('\n'));
  values.rows=4;
  group.append(action('移除此维度',()=>group.remove()));
  el('entityGroups').append(group);
}
listen(el('entityAdd'),'click',()=>entityRow());
function readEntities(){
  const split=row=>row.split('|').map(s=>s.trim());
  return [...el('entityGroups').children].map(group=>{
    const read=name=>group.querySelector('.dimension'+name);
    const required=read('Required').checked;
    const triggers=read('Triggers').value.trim();
    return {name:read('Name').value.trim(), required,
      triggers:required||!triggers?[]:split(triggers),
      values:read('Values').value.split(/\r?\n/).filter(s=>s.trim()).map(split)};
  });
}
function switchEvidence(){
  const enabled=el('evidenceEnabled').checked;
  el('evidenceOptions').hidden=!enabled;
  el('minCoverage').disabled=!enabled;
}
listen(el('evidenceEnabled'),'change',switchEvidence);
function readEvidence(){
  const topics=value('evidenceTopics').split(/\r?\n/).map(line=>line.trim()).filter(Boolean)
    .map(line=>line.split('|').map(term=>term.trim()));
  return {topics,entities:readEntities(),exactIdentifiers:el('exactIdentifiers').checked,
    minCoverage:Number(value('minCoverage')),requireTopic:el('requireTopic').checked};
}
function editRetrieval(row){
  el('planForm').reset();
  el('entityGroups').replaceChildren();
  planRevision=row?.head||0;
  el('planKey').readOnly=!!row;
  text('retrievalTitle',row?refOf(row)+' · 下次保存 v'+(planRevision+1):'新建检索策略');
  const list=el('planVersions');
  list.replaceChildren();
  if(row){
    const c=row.config;
    if(c.evidence){
      (c.evidence.entities||[]).forEach(entityRow);
      el('evidenceEnabled').checked=true;
      el('exactIdentifiers').checked=c.evidence.exactIdentifiers;
      el('minCoverage').value=c.evidence.minCoverage;
      el('requireTopic').checked=c.evidence.requireTopic;
      el('evidenceTopics').value=c.evidence.topics.map(g=>g.join('|')).join('\n');
    }
    el('planKey').value=row.key;
    el('planName').value=c.name;
    el('planEnabled').checked=row.enabled;
    el('retrievalMode').value=c.mode;
    el('additionalBases').value=c.additionalBases.join(', ');
    for(const field of numericFields)el(field).value=c[field];
    for(const field of ['headTail','rerankFallback'])el(field).checked=c[field];
    for(const v of retrievalRows.filter(x=>x.key===row.key)){
      const line=make('div','','row');
      line.append(make('span',refOf(v)+' · '+v.config.mode+' · '+v.createdBy),action('载入',()=>editRetrieval(v)));
      list.append(line);
    }
  }
  switchRetrievalMode();
  switchEvidence();
}
listen(el('newPlan'),'click',()=>editRetrieval());
async function loadPlans(chosen=''){
  retrievalRows=await api('/admin/retrieval');
  planOptions('testPlan',retrievalRows,chosen);
  el('retrievalList').replaceChildren(...retrievalRows.filter(r=>r.head===r.revision)
    .map(r=>action(refOf(r)+(r.enabled?'':' · 已停用'),()=>editRetrieval(r))));
  editRetrieval(retrievalRows.find(r=>refOf(r)===chosen));
}
listen(el('planForm'),'submit',async()=>{
  const id=key('planKey');
  const config={name:value('planName'),mode:value('retrievalMode'),additionalBases:parts('additionalBases'),
    headTail:el('headTail').checked,rerankFallback:el('rerankFallback').checked};
  if(el('evidenceEnabled').checked)config.evidence=readEvidence();
  for(const field of numericFields)config[field]=Number(value(field));
  if(config.mode!=='RERANK')config.minRerank=0;
  const enabled=el('planEnabled').checked;
  if(!enabled && !confirm('停用后引用该策略的全部版本均不可用。确定继续？'))return;
  const row=await api('/admin/retrieval/'+id,'PUT',{expectedRevision:planRevision,enabled,config});
  await loadPlans(refOf(row));
  notify('已保存 '+refOf(row));
});
function fileData(){
  const file=el('ingestFile').files[0];
  if(!file || file.size>1048576)throw Error('请选择不超过 1 MiB 的资料');
  const data=new FormData();
  data.append('file',file);
  data.append('chunkSize',value('chunkSize'));
  data.append('overlap',value('chunkOverlap'));
  return data;
}
listen(el('previewFile'),'click',async()=>{
  el('chunkPreview').replaceChildren();
  const chunks=await api(kbApi+'/preview','POST',fileData());
  el('chunkPreview').replaceChildren(...chunks.map((s,i)=>make('p',(i+1)+' · '+s)));
});
listen(el('ingestFile'),'change',()=>el('chunkPreview').replaceChildren());
listen(el('fileImport'),'submit',async()=>{
  const data=fileData();
  data.append('title',value('jobTitle'));
  if(value('jobModel'))data.append('embeddingRef',value('jobModel'));
  await api(kbApi+'/'+key('jobKb')+'/documents/'+key('jobDoc')+'/jobs','POST',data);
  await loadJobs();
  notify('已入队，稍后刷新任务查看状态');
});
async function loadJobs(){
  const rows=await api(kbApi+'/jobs');
  const names={QUEUED:'排队中',PROCESSING:'处理中',DONE:'已入库',FAILED:'失败'};
  el('jobList').replaceChildren(...rows.map(j=>make('p',
    [dateLabel(j.submitted),j.kb+'/'+j.key,j.title,names[j.state],j.chunks?j.chunks+' 段':'',j.failure].filter(Boolean).join(' · '))));
}
listen(el('refreshJobs'),'click',loadJobs);
