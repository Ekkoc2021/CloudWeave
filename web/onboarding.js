'use strict';

// Views reduce visual noise only. The service remains the authority on every operation.
const onboarding=(()=>{
  let perspective, lessons=false, lookup=0;
  const choices=el('perspectives');
  const manageView=()=>me.admin&&perspective==='manage';
  const buildView=()=>manageView() || perspective==='build'&&(me.admin||me.role==='DEVELOPER');
  const names={manage:'配置管理',build:'开发接入',use:'业务使用'};
  const help={
    manage:'选模板直接编辑，或跟着向导创建第一个助手。',
    build:'先核对已发布版本的契约，再用生产线后端接入。业务密钥不要放进前端。',
    use:'选择已发布的助手开始对话。只填写获准查询的业务信息。'
  };
  function home(){
    const available=me.admin?['manage','build','use']:me.role==='DEVELOPER'?['build','use']:['use'];
    if(!available.includes(perspective))perspective=available[0];
    choices.replaceChildren();
    choices.hidden=available.length<2;
    for(const value of available){
      const button=action(names[value],()=>{
        if(value===perspective)return;
        perspective=value;
        // Reset search and filter before rendering the new set of cards.
        el('appFilter').querySelector('[data-view=all]').click();
        el('search').value='';
        home();
        workbench.draw();
        choices.querySelector('[aria-pressed=true]')?.focus();
      });
      button.dataset.perspective=value;
      button.setAttribute('aria-pressed',String(perspective===value));
      choices.append(button);
    }
    document.body.dataset.desk=perspective;
    document.body.dataset.managed=String(me.admin);
    el('resumeEdit').hidden=!manageView()||!workbench.dirty();
    text('deskHelp',help[perspective]);
    const strip=el('deskActions');
    strip.replaceChildren();
    strip.hidden=manageView();
    if(!strip.hidden){
      const count=make('strong',apps.length+' 个可用助手');
      const card=make('div');
      card.append(count,make('p',buildView()?
          '从「接口」复制调用示例，用运行号串起请求与结果。':
          '从「开始对话」进入，受控工具需要独立复核后再执行。'));
      strip.append(card);
      if(buildView()&&me.admin)strip.append(action('进入联调',()=>go('quality',{tab:'api'}),'primary'));
      if(perspective==='use'&&apps.length===1)strip.append(action('开始使用',()=>openApp(apps[0]),'primary'));
    }
  }
  el('resumeEdit').onclick=()=>{
    if(!running&&workbench.dirty()&&manageView()){
      ++navigation;
      show('edit');
    }
  };
  function chooseEditor(full){
    el('settings').classList.toggle('simpleEdit',!full);
    el('basicView').setAttribute('aria-pressed',String(!full));
    el('fullView').setAttribute('aria-pressed',String(full));
    text('modeHelp',full?'完整配置 · 可调整接口返回、历史、容错与技能路由。':
      '只展开核心字段。高级值保留并生效，发布前请切到专家模式核对。');
  }
  const expert=()=>chooseEditor(true);
  el('basicView').onclick=()=>chooseEditor(false);
  el('fullView').onclick=expert;
  function clearIssue(){
    el('fixDraft').hidden=true;
    el('fixDraft').replaceChildren();
  }
  function editor(){
    clearIssue();
    expert();
  }
  const destinations=[
    [/向量|知识库|检索|片段/,'knowledgeBase','选择已建索引的知识库'],
    [/标识|应用名/,'key','核对名称和唯一标识'],
    [/模型|供应商/,'modelRef','核对模型版本与能力'],
    [/工具|审批|对象/,'bindings','核对工具、授权与必调清单'],
    [/输入契约|输出契约|结构化|Schema/i,'studioContracts','检查输入输出契约'],
    [/业务参数|参数名/,'inputNames','核对业务参数名'],
    [/Skill|技能/i,'studioSkills','核对技能路由'],
    [/历史|记忆/,'historyTurns','核对历史轮数与记忆模板'],
    [/指令/,'instructions','检查系统指令'],
    [/思考|流式|通道/,'deliveryPanel','核对 API 返回设置'],
    [/容错|重试/,'policyRef','核对容错版本']
  ];
  function repair(error){
    const panel=el('fixDraft');
    const row=destinations.find(([re,id])=>re.test(error.message)&&el(id)&&!el(id).closest('[hidden]'));
    const conflict=error.status===409;
    const title=conflict?'配置发生冲突，请先核对最新修订。':'配置需要检查';
    const detail=make('div');
    detail.append(make('b',title),make('p',error.message));
    panel.replaceChildren(detail);
    if(row&&!conflict){
      panel.append(action(row[2],()=>{
        workbench.locate(row[1]);
        el(row[1]).focus({preventScroll:true});
      }));
    }else if(el('key').readOnly&&conflict){
      panel.append(action('重新读取草稿',()=>edit(value('key'))));
    }else{
      panel.append(action('检查配置与样例',()=>workbench.locate('studioDebug')));
    }
    panel.hidden=false;
    panel.scrollIntoView({block:'nearest'});
  }
  el('settings').addEventListener('input',clearIssue);
  const lesson=el('runLesson');
  const steps={
    queue:['排队与准入','检查请求何时被接收，以及何时获得执行机会。'],
    retrieval:['检索知识库','核对召回、证据与引用，缺少证据时不要编造答案。'],
    'skill.match':['匹配技能','从候选中选出与本轮任务相关的业务规范。'],
    'tool.search':['发现工具','检查哪些工具符合任务和授权范围。'],
    generation:['模型处理','模型生成回复或提出调用意图。执行工具由平台负责。'],
    tool:['调用工具','检查对象权限与审批，再查下游回执。'],
    quality:['核对回答','检查结果是否符合契约和证据要求。'],
    evaluation:['评估结果','按规则核对完成情况。'],
    response:['交付结果','按运行号核对终态、引用和事件游标。']
  };
  function showTrace(t){
    const box=el('lessonResults');
    const ms=n=>Number.isFinite(n)?Math.round(n)+' ms':'未记录';
    const states={completed:'完成',failed:'失败',cancelled:'取消',queued:'排队',running:'执行中'};
    const info=make('b',(states[t.status]||'待核对')+' · 总耗时 '+ms(t.total_ms));
    const list=make('ol');
    function line(key,duration){
      const [title,detail]=(Object.hasOwn(steps,key)&&steps[key])||['执行步骤','请从耗时与用量面板核对详细记录。'];
      const li=make('li'),link=make('a',title+' ↗');
      // Never send run identifiers, trace values, prompts or answers into the reader.
      link.href='/learn/trace-lab.html#'+(Object.hasOwn(steps,key)?key:'queue');
      link.target='_blank';
      link.rel='noopener noreferrer';
      li.append(link,make('small',duration),make('p',detail));
      list.append(li);
    }
    line('queue',ms(t.queue_ms));
    for(const step of t.steps||[])if(step.kind==='step.started')line(step.stage,ms(step.stage_ms));
    if(['completed','failed','cancelled'].includes(t.status))line('response',states[t.status]);
    box.replaceChildren(info,list,make('small','从提交到终态统计。步骤计至下一阶段，点击名称查看对应的合成案例与源码位置。'));
  }
  async function readTrace(){
    const ticket=++lookup;
    const id=value('lessonId');
    const box=el('lessonResults');
    if(!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id)){
      box.textContent='请粘贴完整的运行 ID，不能使用会话号或审批单号。';
      return;
    }
    box.textContent='正在核对运行权限与时间线…';
    try{
      const t=await api('/v1/runs/'+id+'/trace');
      if(ticket===lookup&&lesson.open)showTrace(t);
    }catch(e){
      if(ticket===lookup&&lesson.open)box.textContent=[403,404].includes(e.status)?
        '本次运行不可见。请核对登录身份、运行号和步骤通道设置。':'读取失败，请检查登录状态后再试。';
    }
  }
  function resetTrace(){
    ++lookup;
    el('lessonResults').replaceChildren();
  }
  function inspect(id){
    if(!lessons)return;
    resetTrace();
    el('lessonId').value=id||'';
    lesson.showModal();
    if(id)readTrace();
  }
  el('lookupRun').onclick=()=>inspect();
  el('reviewTrace').onclick=()=>{if(reportedRun)inspect(reportedRun.runId);};
  listen(el('traceLookup'),'submit',readTrace);
  el('lessonId').oninput=resetTrace;
  function dismissTrace(){
    el('lessonId').value='';
    resetTrace();
    lesson.close();
  }
  el('closeLesson').onclick=dismissTrace;
  lesson.addEventListener('cancel',event=>{event.preventDefault();dismissTrace();});
  function runVisible(visible){
    el('reviewTrace').hidden=!visible||!lessons;
  }
  // The catalogue has no dependency on a console login or a model credential.
  fetch('/learn/status',{credentials:'omit',redirect:'error',cache:'no-store'})
    .then(r=>r.ok?r.json():null).then(enabled=>{
      lessons=enabled?.enabled===true;
      for(const link of document.querySelectorAll('[data-school]'))link.hidden=!lessons;
      if(lessons&&!el('contextPanel').hidden&&!el('runTrace').hidden)runVisible(true);
    }).catch(()=>{ /* The authoring console remains usable when lessons are unavailable. */ });
  return {home,expert,editor,manageView,buildView,repair,clearIssue,runVisible};
})();
