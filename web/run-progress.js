'use strict';

// Display only verified milestones. Stream events give immediate feedback, the
// authorized trace restores gaps and provides server times after a reconnect.
function runProgress(run){
  const titles={retrieval:'检索知识库',generation:'模型处理',tool:'调用工具',
    'skill.match':'匹配技能','tool.search':'查找工具',evaluation:'评估结果',quality:'检查回答'};
  const states={completed:'已完成',cancelled:'已停止',failed:'运行失败'};
  const duration=ms=>ms>=1000?(ms/1000).toFixed(2)+' 秒':Math.round(ms)+' 毫秒';
  const panel=make('details','','runProgress');
  const title=make('summary'), heading=make('span','执行过程'),status=make('span','等待执行');
  const list=make('ol'),note=make('small');
  const steps=new Map();
  title.append(heading,status);
  panel.append(title,list,note);
  panel.open=true;
  panel.dataset.state='active';
  function line(label,detail){
    const row=make('li'),caption=make('b',label),info=make('span',detail);
    row.append(caption,info);list.append(row);
    return {row,caption,info};
  }
  function reset(){
    steps.clear();list.replaceChildren();
    if(run.approval){
      line('调用已获授权',run.approval.approved+' 人通过 · 申请 '+run.approval.id.slice(0,8));
    }
  }
  reset();
  function step(kind,number,ms,returned){
    const label=titles[kind]||'执行步骤';
    const row=line(label,Number.isFinite(ms)?duration(ms):'');
    if(kind==='tool'&&returned)row.caption.textContent='工具已返回 · '+returned;
    steps.set(number,row);
    return row;
  }
  function observe(evt){
    if(evt.type==='step.started'){
      const entry=step(evt.kind,evt.step);
      status.textContent=entry.caption.textContent;
      return status.textContent;
    }
    if(evt.type==='tool.returned'){
      const entry=steps.get(evt.step);
      if(entry)entry.caption.textContent='工具已返回 · '+evt.name;
      status.textContent='工具已返回';
    }
  }
  function finish(result){
    panel.dataset.state=result.status;
    const state=states[result.status]||'状态待确认';
    const cited=result.citations?.length;
    const summary=state+(cited?' · '+cited+' 处引用':'');
    status.textContent=summary;
    note.textContent='步骤耗时暂不可用';
    api('/v1/runs/'+run.runId+'/trace').then(trace=>{
      if(!panel.isConnected||!Array.isArray(trace.steps))return;
      reset();
      if(Number.isFinite(trace.queue_ms))line('等待调度',duration(trace.queue_ms));
      let index=0;
      for(const item of trace.steps){
        if(item.kind!=='step.started')continue;
        step(item.stage,++index,item.stage_ms,item.returned_tool);
      }
      if(cited)line('回答引用',result.citations.map(c=>c.title).join('、'));
      status.textContent=summary+(Number.isFinite(trace.total_ms)?' · '+duration(trace.total_ms):'');
      note.textContent='耗时从提交运行开始计算，不含人工等待。各步计至下一步或运行结束。';
    }).catch(()=>{ /* Keep the stream and the answer when diagnostics are unavailable. */ });
  }
  function interrupted(){
    panel.dataset.state='unknown';
    status.textContent='连接中断 · 结果待确认';
    note.textContent='请按运行 ID 核对结果，避免重复提交。';
  }
  return {panel,observe,finish,interrupted};
}
