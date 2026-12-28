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
  const allow=value('memoryMode')!=='SHADOW';
  el('personalEnabled').disabled=!allow;
  if(!allow)el('personalEnabled').checked=false;
  el('pinSettings').disabled=el('pinSettings').hidden=!el('personalEnabled').checked;
  const archive=value('archiveMode'), mixed=archive==='HYBRID';
  el('archiveOptions').hidden=!archive;
  el('archiveTerms').disabled=el('archiveTokens').disabled=el('archiveK').disabled=!archive;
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
  const personal=item?.config.personal;
  if(personal){
    el('personalEnabled').checked=true;
    el('pinTerms').value=personal.minTerms??1;
    el('singlePreference').checked=!!personal.singlePreference;
    el('pinReview').value=personal.reviewDays??0;
    el('pinCapacity').value=personal.capacity;
    el('pinK').value=personal.topK;
    el('pinTokens').value=personal.tokens;
    el('pinDays').value=personal.days;
    el('pinPreferences').checked=personal.preferences;
  }
  const archive=item?.config.archive;
  optionList('archiveModel',[['','选择已启用的版本'],...modelOptions('EMBEDDING')],archive?.embeddingRef||'');
  if(archive){
    el('archiveMode').value=archive.mode;
    el('archiveTerms').value=archive.minTerms??1;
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
  if(mode)config.archive={mode,minTerms:+value('archiveTerms'),topK:+value('archiveK'),tokens:+value('archiveTokens'),
    minSimilarity:mode==='HYBRID'?+value('archiveThreshold'):null,
    embeddingRef:mode==='HYBRID'?value('archiveModel'):null,fallback:mode==='HYBRID'&&el('archiveFallback').checked};
  if(el('personalEnabled').checked)config.personal={
    singlePreference:el('singlePreference').checked,reviewDays:+value('pinReview')||null,minTerms:+value('pinTerms'),capacity:+value('pinCapacity'),topK:+value('pinK'),tokens:+value('pinTokens'),
    days:+value('pinDays'),preferences:el('pinPreferences').checked};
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
       d.personalCount?'个人记忆 '+d.personalCount+' 条 · '+d.personalTokens+' token':'',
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

// Only the latest confirmed input can be proposed. Never persist prompts in browser storage.
let personalView;
async function openPersonal(app){
  const view={url:'/v1/agents/'+app.agentKey+'/memories'};
  personalView=view;
  el('personalPanel').hidden=true;
  el('pinList').replaceChildren();
  el('pinForm').hidden=true;
  el('pinForm').reset();
  text('pinQuote','');
  if(!['KEY','ENTERPRISE'].includes(me.channel))return;
  try{
    const page=await api(view.url);
    if(view!==personalView||!page.enabled)return;
    view.entries=page.entries;
    const pending=page.entries.filter(r=>r.reviewRequired).length;
    text('pinSummary','个人记忆 · '+page.entries.length+' / '+page.capacity+(pending?' · 待复核 '+pending:''));
    el('pinKind').options[1].disabled=!page.preferences;
    for(const item of page.entries){
      const row=make('article','','stack');
      row.append(make('strong',item.slot+' · v'+item.revision+(item.kind==='PREFERENCE'?' · 偏好':' · 情景')),
        make('span',item.question||'资料已撤回'),make('small',dateLabel(item.expiresAt)+' 到期'),
        action('移除',async()=>{
          if(view!==personalView||!confirm('移除 '+item.slot+' 并停止使用这条记忆？'))return;
          await api('/v1/memories/'+item.id+'?revision='+item.revision,'DELETE');
          if(view===personalView)await openPersonal(app);
        }));
      row.append(action('隔离错误来源',async()=>{
        if(view!==personalView||!confirm('停止使用同一来源的全部记忆并禁止重新保存。确定隔离？'))return;
        await api(view.url+'/'+item.slot+'/quarantine','POST',{id:item.id,expectedRevision:item.revision});
        if(view===personalView)await openPersonal(app);
      }));
      const due=item.reviewRequired;
      if(due)row.append(make('strong','已暂停 · 待本人核对'));
      else if(item.reviewAt&&Date.parse(item.reviewAt)<Date.parse(item.expiresAt))
        row.append(make('small',dateLabel(item.reviewAt)+' 需复核'));
      if(!due||item.question)row.append(action(due?'原话仍然有效':'暂停使用',async()=>{
        if(view!==personalView||running)return;
        const message=due?'请核对原话。确认后仅供新运行使用，不延长有效期。':'暂停后依赖当前版本的旧回答将无法再查阅。';
        if(!confirm(message+'\n'+(item.question||item.slot)))return;
        await api(view.url+'/'+item.slot+'/review','POST',{id:item.id,expectedRevision:item.revision,
          decision:due?'CONFIRM':'PAUSE',question:due?item.question:undefined});
        if(view===personalView)await openPersonal(app);
      }));
      el('pinList').append(row);
    }
    el('personalPanel').hidden=false;
  }catch{if(view===personalView)notify('个人记忆暂不可用');}
}
function offerMemory(run,question){
  el('pinForm').reset();
  el('pinForm').hidden=question.length>512;
  personalView.proposal={sourceRun:run.runId,question};
  text('pinQuote',question.length>512?'':'拟保存原文 · '+question);
}
listen(el('pinForm'),'submit',async()=>{
  const view=personalView;
  if(!view.proposal||!view.entries||running)return;
  const slot=key('pinSlot');
  const old=view.entries.find(entry=>entry.slot===slot);
  if(old&&!confirm('更正 '+slot+' 的第 '+old.revision+' 版？依赖旧版本的问答将停止展示。'))return;
  await api(view.url+'/'+slot,'PUT',{...view.proposal,kind:value('pinKind'),confirm:el('pinConsent').checked,
    expectedId:old?.id,expectedRevision:old?.revision||0});
  if(view===personalView)await openPersonal(current);
});
