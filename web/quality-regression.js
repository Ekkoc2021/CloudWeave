'use strict';

// The server alone decides whether a release can move. The browser never posts
// a score, run ID or verdict as evidence for this policy.
async function qualityRegression(root, key, draft, active) {
  const base='/admin/agents/'+key, path=base+'/regression';
  const labels={OFF:'未绑定',OTHER_OWNER:'由其他所有者绑定',NOT_READY:'等待配置',
    READY:'待评测',QUEUED:'排队中',RUNNING:'评测中',PASSED:'回归通过',FAILED:'未通过',EXPIRED:'证据到期'};
  const getSuites=offset=>api('/admin/evaluations/suites?offset='+offset);
  const [initial,first]=await Promise.all([api(path),getSuites(0),refresh()]);
  if(!active())return;
  const id=(tag,name,label,kind)=>{
    const node=make(tag,label,kind);
    node.id='quality'+name;
    return node;
  };
  const labelled=(title,control)=>{
    const line=make('label',title);
    line.append(control);
    return line;
  };
  const grid=make('div','','qaGate');
  const form=make('form','','qaPanel'), result=make('div','','qaPanel');
  const enabled=id('input','Enabled'),suite=id('select','Suite'),judge=id('select','Judge');
  const age=id('input','Age'), stats=make('p','','qaNote'), remark=make('p','','qaWarning');
  const save=id('button','Save','保存策略','primary');
  const more=id('button','More','加载更多题集');
  more.type='button';
  enabled.type='checkbox';
  enabled.checked=initial.enabled;
  age.type='number';age.min='5';age.max='1440';age.required=true;
  age.value=initial.maxAgeMinutes||60;
  suite.required=true;
  const suites=new Map();
  let offset=0, policy=initial, edited=false, timer, previousJob=0, pending=false;
  const state=id('span','State','','qaState'),heading=make('h2','发布检查');
  heading.append(state);
  const reason=id('p','Reason'), metrics=make('div','','qaResult');
  const controls=make('div','','qaActions'),evidence=id('div','Evidence');
  state.setAttribute('role','status');
  const call=id('button','Run','立即回归','primary');
  const report=id('button','Report','逐题报告');
  const publish=id('button','Publish','发布此版本','primary');
  const check=id('button','Status','更新状态');
  const jobHint=make('small');
  controls.append(call,report,check,publish);
  result.append(heading,reason,metrics,jobHint,evidence,controls);
  function addPage(items) {
    offset+=items.length;
    for(const s of items)suites.set(s.id,s);
    more.hidden=items.length<50;
    const current=suite.value||initial.suiteId;
    suite.replaceChildren(new Option('请选择已保存的题集版本',''));
    const latest=new Map();
    for(const s of suites.values())latest.set(s.key,Math.max(latest.get(s.key)||0,s.revision));
    for(const s of suites.values()){
      const old=latest.get(s.key)>s.revision;
      const option=new Option(s.name+' · '+s.key+' v'+s.revision+(old?' · 历史版':''),s.id);
      option.disabled=old;
      suite.append(option);
    }
    if(current&&!suites.has(current))suite.append(new Option('已绑定版本 · '+current,current));
    suite.value=current||'';
  }
  addPage(first);
  judge.append(new Option('规则计分，不调用裁判',''));
  for(const a of apps.filter(a=>a.mode==='CHAT'&&a.agentKey!==key)){
    judge.append(new Option(a.name+' · '+a.agentKey,a.agentKey));
  }
  if(initial.judgeKey&&!Array.from(judge.options).some(o=>o.value===initial.judgeKey)){
    judge.append(new Option('需核对 · '+initial.judgeKey,initial.judgeKey));
  }
  judge.value=initial.judgeKey||'';
  const toggle=make('label');
  toggle.append(enabled,make('span','发布时自动运行评测'));
  const actions=make('div','','qaActions');
  const library=make('button','管理题集');
  library.type='button';
  actions.append(save,library);
  form.append(make('h2','自动回归策略'),toggle,
      make('p','在投放前单独评测当前草稿。真实模型和独立裁判会消耗配额，请只绑定获准提交的题集。'),
      labelled('回归题集',suite),more,stats,labelled('独立裁判 · 纯对话 Agent',judge),
      labelled('证据有效期（5–1440 分钟）',age),remark,actions);
  grid.append(form,result);
  root.replaceChildren(grid);
  releaseChecks.setup(evidence.id,draft);
  function field(label,value) {
    const row=make('div');
    row.append(make('span',label),make('code',String(value)));
    metrics.append(row);
  }
  function validate() {
    const s=suites.get(suite.value);
    const needsJudge=!!s?.policy.requiredMetrics.includes('judge');
    const unsupported=s?.policy.requiredMetrics.includes('memory')||s?.questions.some(q=>q.checks);
    const on=enabled.checked;
    stats.textContent=s ? s.questions.length+' 题 · 最低分 '+s.policy.minScore+
        ' · 必测 '+s.policy.requiredMetrics.join(' / ') : '请选择自己创建的最新题集。';
    for(const item of [suite,judge,age,more])item.disabled=!on;
    judge.required=on&&needsJudge;
    const warning= !on ? '禁用后不再自动回归，部署侧强制发布限制仍然有效。'
      : !policy.liveEnabled ? '此部署未开放在线评测，请联系运维。'
      : !policy.owned ? '当前策略属于另一位项目所有者，保存将使用你的题集重新绑定。'
      : unsupported ? '该题集需要回放证据，不能用于候选版本在线回归。'
      : needsJudge&&!judge.value ? '该题集要求独立裁判。'
      : edited ? '策略尚未保存，请保存后再执行。' : '';
    remark.hidden=!warning;
    remark.textContent=warning;
    save.disabled=pending||!edited||on&&(!policy.liveEnabled||unsupported||!suite.value);
    call.disabled=publish.disabled=pending||edited;
  }
  function draw(s) {
    clearTimeout(timer);
    policy=s;
    state.dataset.state=s.state;
    state.textContent=labels[s.state]||s.state;
    const busy=['QUEUED','RUNNING'].includes(s.state);
    const stale=draft.revision!==s.draftRevision || draft.deploymentVersion!==s.deploymentVersion;
    reason.textContent=stale?'草稿或线上版本已改变。请刷新后重新确认。':s.reason||'';
    metrics.replaceChildren();
    field('候选草稿','v'+s.draftRevision);
    field('策略修订','v'+s.revision);
    if(s.jobId){
      field('任务编号',s.jobId);
      field('已完成',(s.completed||0)+' / '+s.total);
      if(s.total>0){
        const progress=make('progress');
        progress.max=s.total;progress.value=s.completed||0;
        progress.setAttribute('aria-label','回归完成题数');
        metrics.append(progress);
      }
    }
    if(s.validUntil)field('有效至',new Date(s.validUntil).toLocaleString());
    jobHint.textContent=busy?'正在读取评测进度。完成后请复核结果再发布。':
        '回归通过后仍会检查线上版本、灰度要求及部署门禁。刷新状态不会提交任务。';
    report.hidden=!s.jobId||!s.owned;
    call.hidden=stale||!s.liveEnabled||!['READY','FAILED','EXPIRED'].includes(s.state);
    call.textContent=s.state==='FAILED'?'重新评测':'立即回归';
    publish.hidden=stale||s.state!=='PASSED'||!s.owned;
    publish.textContent=draft.requiresCanary&&draft.activeId?'转到灰度发布':'发布此版本';
    evidence.hidden=publish.hidden || (!draft.requiresEvaluation&&!draft.requiresCanary);
    validate();
    if(busy&&!stale)timer=setTimeout(()=>update().catch(error=>{if(active())notify(error.message);}),1800);
  }
  async function update() {
    if(!active()||pending)return;
    const job=++previousJob;
    const next=await api(path);
    if(!active()||job!==previousJob)return;
    if(next.revision!==policy.revision) {
      clearTimeout(timer);
      root.replaceChildren(make('p','他人已修改策略。请刷新并重新核对策略和评测任务。','qaPanel'));
      return;
    }
    draw(next);
  }
  async function mutate(task) {
    if(pending||!active())return;
    ++previousJob;
    clearTimeout(timer);
    form.inert=result.inert=pending=true;
    try { await task(); }
    finally {
      form.inert=result.inert=pending=false;
      if(active())validate();
    }
  }
  form.addEventListener('input',()=>{edited=true;validate();});
  listen(more,'click',async()=>{
    const items=await getSuites(offset);
    if(active()){addPage(items);validate();}
  });
  listen(library,'click',()=>go('evaluations',{suite:true}));
  form.addEventListener('submit',async event=>{
    event.preventDefault();
    try {
      await saveBinding();
    } catch(error) {
      if(active())notify(error.message);
    }
  });
  async function saveBinding(){
    if(!edited)return;
    if(!confirm(enabled.checked?'确认绑定题集？后续发版会执行真实模型评测。':'确认停止该 Agent 的自动回归？'))return;
    const body={expectedRevision:policy.revision,enabled:enabled.checked};
    if(body.enabled)Object.assign(body,{suiteId:suite.value,judgeKey:judge.value||null,maxAgeMinutes:Number(age.value)});
    await mutate(async()=>{
      const saved=await api(path,'PUT',body);
      if(!active())return;
      edited=false;
      enabled.checked=saved.enabled;
      if(!saved.enabled){suite.value=judge.value='';}
      draw(saved);
      notify('回归策略已保存');
    });
  }
  listen(check,'click',update);
  listen(report,'click',()=>go('evaluations',{job:policy.jobId}));
  listen(call,'click',()=>mutate(async()=>{
    if(!confirm('确认对草稿 v'+draft.revision+' 执行在线回归？将消耗模型配额，不会切换线上流量。'))return;
    const next=await api(path+'/run','POST',{revision:draft.revision,
      expectedDeploymentVersion:draft.deploymentVersion,expectedRevision:policy.revision});
    if(active())draw(next);
  }));
  listen(publish,'click',()=>mutate(async()=>{
    if(draft.requiresCanary&&draft.activeId) {
      await go('production');
      if(!el('production').hidden) {
        el('rollKey').value=key;
        el('rollKey').dispatchEvent(new Event('change'));
      }
      return;
    }
    if(!confirm('发布通过回归的草稿 v'+draft.revision+'，切换当前线上版本？'))return;
    try {
      await api(base+'/publish','POST',{revision:draft.revision,
        expectedDeploymentVersion:draft.deploymentVersion,evidence:releaseChecks.evidence(evidence.id)});
    } catch(error) {
      if(active())draw(await api(path));
      throw error;
    }
    if(active()) {
      await go('quality',{key,tab:'api'});
      notify('已发布 '+draft.spec.name+' v'+draft.revision);
    }
  }));
  draw(initial);
  return ()=>clearTimeout(timer);
}
