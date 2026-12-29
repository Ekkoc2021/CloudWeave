'use strict';
(() => {
  const root='/admin/evaluations', base=root+'/plans', panel=el('evPlans'), form=el('evPlanForm');
  const rows=el('planRows'), jobs=el('planBase'), high=()=>value('planRisk')==='HIGH';
  const labels={PENDING:'待复核',ACTIVE:'执行中',STOPPED:'已停止',ALERT:'告警停发',DONE:'已完成'};
  const notices={BLOCKED_409:'版本变化或调度冲突',BLOCKED_403:'授权失效',BLOCKED_404:'版本或身份不可用',
    BUDGET_RESERVE:'不足一批预算',BUDGET_EXCEEDED:'累计超支',INCOMPLETE_JOB:'任务未完成',
    MISSING_USAGE:'用量缺失',REGRESSION:'质量回退',MANUAL_STOP:'人工停止',DISPATCH_ERROR:'调度异常'};
  let epoch=0, offset=0, cursor=0;
  const visible=()=>!panel.hidden&&!el('evaluations').hidden;
  const action=(p,verb,title)=>{
    const button=make('button',title);
    listen(button,'click',async()=>{
      const seq=epoch;
      if(!confirm((verb==='approve'?'将按该计划调用模型并可能产生费用。':'仅停止后续派发，在途任务请到评测任务中取消。')+'确认'+title+'？'))return;
      button.disabled=true;
      try {
        await api(base+'/'+p.id+'/'+verb,'POST');
        if(seq===epoch)await refresh();
      }finally{button.disabled=false;}
    });
    return button;
  };
  function draw(p,enabled){
    const s=p.spec, line=make('article','','stack');
    line.append(make('strong',labels[p.state]+' · '+p.owner+' → '+(p.reviewer||'待确认')),
      make('small','计划 '+p.id+' · 基线 '+s.baseline),
      make('small','目标 '+p.target.agentKey+' · '+p.target.releaseId+' · '+p.target.cases+' 题 · '+p.target.suiteId),
      make('small',p.target.judgeKey?'裁判 '+p.target.judgeKey+' · '+p.target.judgeReleaseId:'仅规则评分'),
      make('div',s.risk+' · 每 '+s.intervalSeconds+' 秒 · '+s.samplePercent+'% · 时段 '+p.slot+'/'+s.slots+' · 已发 '+p.launched+' 批'),
      make('div','已结算 '+p.tokens+'/'+s.tokenBudget+' Token · 单批预估 '+p.reserved));
    if(p.lastJob)line.append(make('small','最近批次 '+p.lastJob));
    if(p.due)line.append(make('small','预计下次检查 '+new Date(p.due).toLocaleString()));
    if(p.notice)line.append(make('div',notices[p.notice]||p.notice,'evCue'));
    const buttons=make('div','','actions');
    if(enabled&&p.canApprove)buttons.append(action(p,'approve','批准执行'));
    if(['PENDING','ACTIVE'].includes(p.state))buttons.append(action(p,'stop',p.mine?'停止计划':'拒绝或停止'));
    line.append(buttons);
    rows.append(line);
  }
  async function more(seq){
    const list=await api(root+'/jobs?offset='+cursor);
    if(seq!==epoch)return;
    cursor+=list.length;
    for(const j of list)if(j.mode==='LIVE'&&j.status==='COMPLETED')jobs.add(new Option(j.agentKey+' · '+j.id,j.id));
    el('planMoreJobs').disabled=list.length<100;
  }
  async function refresh(){
    const seq=++epoch;
    rows.replaceChildren();
    jobs.replaceChildren();
    cursor=0;form.hidden=true;
    if(!visible()){offset=0;return;}
    const page=await api(base+'?offset='+offset);
    if(seq!==epoch)return;
    el('planHelp').textContent=page.enabled?'需另一位项目负责人审批。最短间隔 '+page.minimum+' 秒。':'调度已停用，仍可查看和停止已有计划。';
    el('planPrev').disabled=offset===0;
    el('planNext').disabled=page.plans.length<50;
    for(const plan of page.plans)draw(plan,page.enabled);
    if(!page.plans.length)rows.append(make('small','本页没有计划'));
    if(page.enabled){
      el('planInterval').min=page.minimum;
      await more(seq);
      if(seq===epoch)form.hidden=false;
    }
  }
  listen(el('planRefresh'),'click',refresh);
  listen(el('planMoreJobs'),'click',()=>more(epoch));
  listen(el('planPrev'),'click',()=>{offset=Math.max(0,offset-50);return refresh();});
  listen(el('planNext'),'click',()=>{offset+=50;return refresh();});
  el('planRisk').onchange=()=>{
    el('planRate').disabled=high();
    if(high())el('planRate').value=100;
  };
  listen(form,'submit',async()=>{
    const seq=epoch;
    form.inert=true;
    try{
      await api(base,'POST',{baseline:value('planBase'),risk:value('planRisk'),
        intervalSeconds:+value('planInterval'),slots:+value('planSlots'),samplePercent:+value('planRate'),
        tokenBudget:+value('planBudget')});
      if(seq===epoch){offset=0;await refresh();}
    }finally{form.inert=false;}
  });
  const watch=new MutationObserver(()=>refresh().catch(e=>notify(e.message)));
  for(const node of [panel,el('evaluations')])watch.observe(node,{attributes:true,attributeFilter:['hidden']});
})();
