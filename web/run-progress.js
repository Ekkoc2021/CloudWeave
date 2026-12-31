'use strict';

// Display only verified milestones. Stream events give immediate feedback, the
// authorized trace restores gaps and provides server times after a reconnect.
function runProgress(run){
  const titles={retrieval:'检索知识库',generation:'模型处理',tool:'调用工具',
    'skill.match':'匹配技能','tool.search':'查找工具',evaluation:'评估结果',quality:'检查回答'};
  const states={completed:'已完成',cancelled:'已停止',failed:'运行失败'};
  const duration=ms=>ms>=1000?(ms/1000).toFixed(2)+' 秒':Math.round(ms)+' 毫秒';
  const panel=make('details','','runProgress');
  const title=make('summary'), heading=make('span','Agent 执行过程'),status=make('span','等待执行');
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
    if(evt.apiOutput)panel.hidden=evt.apiOutput.steps!=='STREAM';
    if(evt.result?.steps){
      panel.hidden=false;
      for(const item of evt.result.steps)observe(item);
    }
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
  function finish(result,onTraceReady=()=>{}){
    if(panel.hidden)return;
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
      onTraceReady();
    }).catch(()=>{ /* Keep the stream and the answer when diagnostics are unavailable. */ });
  }
  function interrupted(){
    panel.dataset.state='unknown';
    status.textContent='连接中断 · 结果待确认';
    note.textContent='请按运行 ID 核对结果，避免重复提交。';
  }
  return {panel,observe,finish,interrupted};
}

// Independent of the Agent timeline. Only explicit provider fields are accepted.
// Never parse markup from a model or infer thoughts from the answer and tool events.
function modelThinking(){
  const panel=make('details','','modelThinking');
  const summary=make('summary'),label=make('strong','模型思考'),status=make('span');
  const content=make('div','','thinkingBody');
  const hint=make('small','');
  summary.append(label,status);
  panel.append(summary,content,hint);
  panel.hidden=true;
  hint.hidden=true;
  let touched=false,lastStep,body,count=0,length=0,missing=false;
  summary.addEventListener('click',()=>{touched=true;});
  function observe(evt){
    for(const item of evt.result?.reasoning||[])observe(item);
    if(evt.type!=='reasoning.delta'){
      if(!panel.hidden&&panel.dataset.state==='live'&&
          (evt.type==='answer.delta'||evt.type==='step.started')){
        panel.dataset.state='paused';
        status.textContent='已接收 · '+length+' 字';
      }
      return;
    }
    if(panel.hidden){
      panel.hidden=false;
      panel.open=true;
    }
    if(evt.truncated||typeof evt.text!=='string'){
      missing=true;
      hint.hidden=false;
      hint.textContent='部分片段已过期、超过展示长度或来自其他运行节点。';
    }
    if(typeof evt.text!=='string'||!evt.text)return;
    const follow=content.scrollTop+content.clientHeight>=content.scrollHeight-28;
    if(!body||evt.step!==lastStep){
      lastStep=evt.step;
      body=make('div','','thinkingText');
      content.append(make('b','第 '+(++count)+' 段 · 模型调用步骤 '+evt.step),body);
    }
    body.append(document.createTextNode(evt.text));
    length+=Array.from(evt.text).length;
    panel.dataset.state='live';
    status.textContent='思考中 · '+length+' 字';
    if(follow&&panel.open)content.scrollTop=content.scrollHeight;
  }
  function finish(result){
    if(panel.hidden)return;
    const completed=result.status==='completed';
    panel.dataset.state='settled';
    const state=missing?'片段不完整':completed?'思考结束':'已中断';
    status.textContent=state+(count?' · '+count+' 段 · '+length+' 字':'');
    if(!touched&&completed&&!missing)panel.open=false;
  }
  return {panel,observe,finish};
}

// Both chat and the workbench resume the same run. EOF is not a terminal event:
// a proxy can close a successful HTTP response before the FINAL fields arrive.
async function readRunEvents(path, observe, active = () => true, retrying = () => {}) {
  let seq = 0;
  const ended = new Set(['run.completed', 'run.failed', 'run.cancelled']);
  for (let attempt = 0; attempt < 3 && active(); attempt++) {
    if (attempt) {
      retrying();
      await new Promise(resolve => setTimeout(resolve, 400));
      if (!active()) return;
    }
    let stream;
    try {
      stream = await api(path+'/events', 'GET', undefined, {'Last-Event-ID': String(seq)}, true);
    } catch (error) {
      if (error.status && error.status < 500) throw error;
      continue;
    }
    if (!stream) break;
    const reader = stream.body.pipeThrough(new TextDecoderStream()).getReader();
    let pending = '';
    try {
      while (active()) {
        let part;
        try { part = await reader.read(); }
        catch { break; }
        if (!active()) return;
        if (part.done) break;
        const frames = (pending + part.value).split(/\r?\n\r?\n/);
        pending = frames.pop();
        for (const frame of frames) {
          const data = frame.split(/\r?\n/).filter(line => line.startsWith('data:'))
            .map(line => line.slice(5).trimStart()).join('\n');
          if (!data) continue;
          const event = JSON.parse(data);
          if (event.seq <= seq) continue;
          if (event.seq !== seq + 1) throw Error('事件序号中断，请重新读取运行记录');
          seq = event.seq;
          observe(event);
          if (ended.has(event.type)) return event.result?.run || api(path);
        }
      }
    } finally {
      await reader.cancel().catch(() => {});
    }
  }

  if (!active()) return;
  const result = await api(path+'/result');
  if (!active()) return;
  if (['queued','running'].includes(result.run.status))
    throw Error('事件流中断，请根据运行 ID 查询结果');
  // A cursor can represent a hidden FINAL field. Only STREAM items may have
  // already been rendered, so deduplicate just those by their original sequence.
  const remaining = channel => {
    const items = result[channel];
    return result.apiOutput[channel] === 'STREAM' ? items?.filter(item => item.seq > seq) : items;
  };
  observe({apiOutput:result.apiOutput, result:{
    steps:remaining('steps'), reasoning:remaining('reasoning')
  }});
  return result.run;
}
