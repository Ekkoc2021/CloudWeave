'use strict';

let memoryTemplates=[], memoryRevision=0, reportedRun;
const memoryNumbers={
  tokenBudget:'tokenBudget',archiveTurns:'archiveTurns',keepTurns:'keepTurns',summaryTokens:'summaryTokens',
  hotTokens:'hotTokens',anchorEvery:'anchorEvery',retentionDays:'retentionDays',shadowTimeoutMs:'shadowTimeoutMs',
  warn:'memWarn',ready:'memReady',compact:'memCompact'
};
function memoryPreview(){
  const mode=value('memoryMode'), basic=mode==='WINDOW';
  el('structuredFields').hidden=el('memHelp').hidden=basic;
  el('shadowFields').hidden=mode!=='SHADOW';
  for(const f of el('structuredFields').querySelectorAll('input'))f.disabled=basic;
  el('shadowTimeoutMs').disabled=mode!=='SHADOW';
  const [w,r,c]=['memWarn','memReady','memCompact'].map(k=>Number(value(k)));
  const archive=value('archiveMode'), mixed=archive==='HYBRID';
  el('archiveOptions').hidden=!archive;
  el('archiveTokens').disabled=el('archiveK').disabled=!archive;
  el('archiveModelField').hidden=el('archiveFallbackField').hidden=!mixed;
  el('archiveModel').required=mixed;
  el('archiveThreshold').disabled=el('archiveThresholdField').hidden=!mixed;
  const n=Number(value('tokenBudget'));
  text('budgetPreview',w<r && r<c ?
    ['提示','准备',basic?'窗口上限预警':'触发压缩'].map((label,i)=>label+' '+Math.ceil([w,r,c][i]*n/100)).join(' · ')+
    ' token。轮数和字符上限也会触发裁剪。' : '请按提示、准备、压缩的顺序递增设置。');
}
function editMemory(item){
  el('memoryForm').reset();
  el('memoryKey').readOnly=!!item;
  memoryRevision=item?.head||0;
  text('memoryTitle',item?refOf(item)+' · 下次保存 v'+(memoryRevision+1):'新建模板');
  el('memoryVersions').replaceChildren();
  const archive=item?.config.archive;
  optionList('archiveModel',[['','选择已启用的版本'],...modelOptions('EMBEDDING')],archive?.embeddingRef||'');
  if(archive){
    el('archiveMode').value=archive.mode;
    el('archiveK').value=archive.topK;
    el('archiveTokens').value=archive.tokens;
    el('archiveFallback').checked=archive.fallback;
    el('archiveThreshold').value=archive.minSimilarity??0.65;
  }
  if(item){
    const p=item.config;
    el('memoryKey').value=item.key;
    el('memoryName').value=p.name;
    el('memoryMode').value=p.mode;
    el('memoryEnabled').checked=item.enabled;
    for(const [k,id] of Object.entries(memoryNumbers)){
      if(p.mode==='WINDOW' && el('structuredFields').contains(el(id)))continue;
      el(id).value=p[k];
    }
    for(const v of memoryTemplates.filter(x=>x.key===item.key)){
      const row=make('div','','row');
      row.append(make('span',refOf(v)+' · '+v.config.mode+' · '+v.createdBy),action('载入',()=>editMemory(v)));
      el('memoryVersions').append(row);
    }
  }
  memoryPreview();
}
async function loadMemory(chosen){
  [memoryTemplates,modelRows]=await Promise.all([api('/admin/memory'),api('/admin/models')]);
  el('memoryList').replaceChildren(...memoryTemplates.filter(x=>x.head===x.revision)
    .map(x=>action(refOf(x)+(x.enabled?'':' · 已停用'),()=>editMemory(x))));
  editMemory(memoryTemplates.find(x=>refOf(x)===chosen));
}
el('memoryForm').addEventListener('input',memoryPreview);
listen(el('newMemory'),'click',()=>editMemory());
listen(el('memoryForm'),'submit',async()=>{
  const config={name:value('memoryName'),mode:value('memoryMode')};
  for (const [k,id] of Object.entries(memoryNumbers))config[k]=Number(value(id));
  if(config.mode==='WINDOW')Object.assign(config,{summaryTokens:0,hotTokens:0,anchorEvery:0,keepTurns:0});
  if(config.mode!=='SHADOW')config.shadowTimeoutMs=2000;
  const mode=value('archiveMode');
  if(mode)config.archive={mode,topK:+value('archiveK'),tokens:+value('archiveTokens'),
    minSimilarity:mode==='HYBRID'?+value('archiveThreshold'):null,
    embeddingRef:mode==='HYBRID'?value('archiveModel'):null,fallback:mode==='HYBRID'&&el('archiveFallback').checked};
  const enabled=el('memoryEnabled').checked;
  if(!enabled && !confirm('停用所有版本？已绑定的应用会停止提供服务。'))return;
  const saved=await api('/admin/memory/'+key('memoryKey'),'PUT',{expectedRevision:memoryRevision,enabled,config});
  await loadMemory(refOf(saved));
  notify('已保存 '+refOf(saved));
});
function resetMemoryReport(){
  reportedRun=null;
  el('runTimeline').replaceChildren();
  el('contextPanel').hidden=true;
}
function rememberRun(run){
  reportedRun=run;
  el('runTimeline').replaceChildren();
  text('contextReport','当前会话 · 正在准备上下文');
  el('contextPanel').hidden=false;
}
async function refreshMemoryReport(run){
  try{
    const d=await api('/v1/runs/'+run.runId+'/context');
    if(reportedRun!==run)return;
    const pressure={NORMAL:'正常',WARN:'提示',READY:'即将压缩',COMPACT:'达到高水位'};
    text('contextReport',!d.profile?'当前会话 · 未使用记忆模板':
      [d.profile,pressure[d.pressure],d.compacted?'已压缩':'',d.anchored?'目标提醒':'',
       '完整 '+d.recent+' 轮','摘要 '+d.fields+' 项','历史约 '+d.historyTokens+' token',
       d.archiveMode&&d.archiveMode!=='OFF'?d.archiveMode+' 召回 '+d.retrieved+' 条':'',
       d.excluded?'排除 '+d.excluded+' 轮':'',d.shadow==='OFF'?'':'影子 '+d.shadow+' '+d.shadowMs+'ms'].filter(Boolean).join(' · '));
  }catch{
    if(reportedRun===run)text('contextReport','上下文诊断暂不可用');
  }
}
listen(el('clearMemory'),'click',async()=>{
  if(!reportedRun || running || !confirm('永久清除当前会话在这个发布版本的问答、来源与回放？其他版本和必要的审计记录保留。'))return;
  const chosen=reportedRun;
  const result=await api('/v1/conversations/'+chosen.conversationId+'/memory?releaseId='+chosen.releaseId,'DELETE');
  if(chosen===reportedRun)openApp(current);
  notify('已清除 '+result.erased+' 条运行记录的内容'+(result.pendingCleanup?'，远端清理待确认':''));
});
