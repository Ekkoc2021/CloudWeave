'use strict';
// The saved definition is the single source for both the board and the form.
const flowEditor = (() => {
  const palette = {
    AGENT:['应用','#13725a'], ROUTE:['条件路由','#9c571d'], PARALLEL:['并行汇聚','#3c5aaf'],
    APPROVAL:['人工审批','#904474'], CHECKPOINT:['暂停恢复','#7652a0'], FORMAT:['格式化','#416579']
  };
  const board = el('flowBoard');
  const hint = el('flowHint').textContent;
  let history = [], nodes = [], entry, selected, pending;
  const current = () => nodes.find(n=>n.id===selected);
  const appKey = i => (apps[i] || apps[0])?.agentKey || '';
  const job = i => ({agent:appKey(i),task:''});
  const head = k => history.find(h=>h.key===k && h.head===h.revision);
  function add(kind) {
    if(nodes.length>=16) throw Error('每张图最多 16 个节点');
    let seq=1;
    while(nodes.some(n=>n.id==='n'+seq)) seq++;
    const id='n'+seq;
    const n={id,kind,label:palette[kind][0],input:'last',next:'END',x:35,y:30};
    const prev=current();
    if(prev) {
      n.x=Math.min(4096,prev.x+245);
      n.y=prev.y;
      if(prev.next==='END') prev.next=id;
    }
    while(n.y<4096 && nodes.some(x=>x.x===n.x && x.y===n.y)) n.y=Math.min(n.y+170,4096);
    if(kind==='AGENT') n.jobs=[job(0)];
    if(kind==='PARALLEL') Object.assign(n,{jobs:[job(0),job(1)],merge:'NUMBERED'});
    if(kind==='ROUTE') Object.assign(n,{test:'CONTAINS',operand:'专线',match:'END'});
    if(kind==='APPROVAL') Object.assign(n,{review:'ADMIN',text:'请复核输出内容'});
    if(kind==='FORMAT') n.text='{value}';
    if(!nodes.length) entry=id;
    nodes.push(n);
    select(id,true);
  }
  function select(id,reveal=false) {
    selected=id;
    pending=null;
    text('flowHint',hint);
    draw();
    inspect();
    if(reveal && current()) board.querySelector('.focused').scrollIntoView({block:'nearest',inline:'nearest'});
  }
  function layout() {
    // Longest path layering, bounded even for cycles during editing.
    const depth=new Map(), rows=new Map();
    function visit(id,level,seen) {
      if(seen.has(id) || (depth.get(id)??-1)>=level) return;
      const n=nodes.find(x=>x.id===id);
      if(!n) return;
      depth.set(id,level);
      for(const out of [n.match,n.next]) visit(out,level+1,new Set([...seen,id]));
    }
    visit(entry,0,new Set());
    for(const n of nodes) {
      const d=depth.get(n.id)??0, r=rows.get(d)||0;
      n.x=32+253*d;
      n.y=34+180*r;
      rows.set(d,r+1);
    }
    draw();
  }
  function wires() {
    board.style.width=Math.max(530,...nodes.map(n=>n.x+230))+'px';
    board.style.height=Math.max(510,...nodes.map(n=>n.y+185))+'px';
    const svg=board.firstElementChild;
    svg.replaceChildren();
    for(const n of nodes) for(const out of ['match','next']) {
      const dest=nodes.find(d=>d.id===n[out]);
      if(!dest) continue;
      const x=n.x+184, y=n.y+(out==='match'?51:86), a=dest.x, b=dest.y+61;
      const line=document.createElementNS(svg.namespaceURI,'path');
      const color=out==='match'?'#b26a18':'#297963';
      line.setAttribute('d', 'M'+x+' '+y+' C'+(x+68)+' '+y+' '+(a-68)+' '+b+' '+a+' '+b+
        ' m-7 -5 l7 5 -7 5');
      line.setAttribute('stroke',color);
      line.setAttribute('stroke-width','2.2');
      if(out==='match') line.setAttribute('stroke-dasharray','6 3');
      line.setAttribute('fill','none');
      svg.append(line);
    }
  }
  function drag(handle,n,card) {
    let origin;
    const bound=v=>Math.min(4096,Math.max(0,Math.round(v)));
    handle.onpointerdown=e=>{
      if(pending) return;
      origin={x:e.clientX-n.x,y:e.clientY-n.y};
      handle.setPointerCapture(e.pointerId);
    };
    handle.onpointermove=e=>{
      if(!origin) return;
      n.x=bound(e.clientX-origin.x);
      n.y=bound(e.clientY-origin.y);
      card.style.left=n.x+'px';
      card.style.top=n.y+'px';
      wires();
    };
    handle.onlostpointercapture=()=>{origin=null;};
  }
  function draw() {
    const count=nodes.reduce((total,n)=>total+(n.jobs?.length||0),0);
    text('flowSize',nodes.length+'/16 节点 · '+count+'/8 应用任务'+(count>5?' · 超过 5 项，建议复核成本和并行收益':''));
    const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
    svg.setAttribute('width','100%');
    svg.setAttribute('height','100%');
    board.replaceChildren(svg);
    for(const n of nodes) {
      const [name,color]=palette[n.kind];
      const card=make('div','','wfNode'+(selected===n.id?' focused':''));
      card.dataset.node=n.id;
      card.style.setProperty('--wf',color);
      Object.assign(card.style,{left:n.x+'px',top:n.y+'px'});
      const title=make('div','⠿ '+(entry===n.id?'入口 · ':'')+name+' · '+n.id,'wfDrag');
      drag(title,n,card);
      const ports=make('div','','actions');
      function port(out,label) {
        const btn=action(label+' → '+n[out],e=>{
          e.stopPropagation();
          pending={n,out};
          text('flowHint','选择目标节点连接 '+n.id+' 的「'+label+'」出口。按 Esc 取消。');
        });
        btn.title=btn.textContent;
        ports.append(btn);
      }
      if(n.kind==='ROUTE') port('match','命中');
      port('next',n.kind==='ROUTE'?'默认':'下步');
      const sub=n.jobs?.length?n.jobs.map(j=>j.agent).join(' + '):n.operand||n.text||'等待恢复';
      card.append(title,make('b',n.label),make('small',sub),ports);
      card.onclick=()=>{
        if(pending && pending.n!==n) pending.n[pending.out]=n.id;
        select(n.id);
      };
      board.append(card);
    }
    wires();
  }
  function inspect() {
    const form=el('flowInspector'), n=current();
    form.replaceChildren();
    if(!n) return form.append(make('p','选择上方节点类型开始编排'));
    function field(target,k,title,options,parent=form) {
      const label=make('label',title);
      const control=make(options?'select':k==='text'||k==='task'?'textarea':'input');
      control.dataset.prop=k;
      if(options) {
        for(const [id,name] of options) control.add(new Option(name,id));
        if(target[k] && !options.some(i=>i[0]===target[k])) control.add(new Option(target[k]+' · 不可用',target[k]));
      }
      control.value=target[k]??'';
      control.oninput=()=>{target[k]=control.value;draw();};
      label.append(control);
      parent.append(label);
      return control;
    }
    const others=nodes.filter(x=>x!==n).map(x=>[x.id,x.id+' · '+x.label]);
    const outs=[['END','结束'],...others];
    form.append(make('h3',n.id+' · '+palette[n.kind][0]),action(entry===n.id?'当前入口':'设为入口',()=>{
      entry=n.id;
      select(n.id);
    }));
    field(n,'label','节点名称');
    field(n,'input','数据来源',[['last','上一步输出'],['input','原始请求'],...others]);
    const parallel=n.kind==='PARALLEL';
    (n.jobs||[]).forEach((j,i)=>{
      const box=make('div','','wfJob stack');
      form.append(box);
      field(j,'agent','应用 '+(i+1),[['','选择已发布应用'],...apps.map(a=>[a.agentKey,a.name+' · '+a.agentKey])],box);
      field(j,'task','任务说明（可选）',null,box);
      if(parallel && n.jobs.length>2) box.append(action('移除分支',()=>{n.jobs.splice(i,1);select(n.id);}));
    });
    if(parallel) {
      if(n.jobs.length<5) form.append(action('添加分支',()=>{n.jobs.push(job(n.jobs.length));select(n.id);}));
      field(n,'merge','按声明顺序汇聚',[['NUMBERED','序号与应用名'],['LINES','逐行拼接'],['UNIQUE','整段去重']]);
    }
    if(n.kind==='ROUTE') {
      field(n,'test','判断方式',[['CONTAINS','包含'],['PREFIX','开头是'],['EQUALS','完全相同']]);
      field(n,'operand','判断值');
      field(n,'match','命中出口',outs);
    }
    if(n.kind==='APPROVAL') {
      const effect=field({kind:n.effect?.kind||''},'kind','审批通过后执行',[['','仅复核'],['EXPORT_REPORT','生成限时报告'],['PAUSE_SCHEDULE','停用指定调度'],['DISPATCH_TICKET','派发工单']]);
      effect.oninput=()=>{
        n.effect=effect.value?{kind:effect.value}:null;
        if(['PAUSE_SCHEDULE','DISPATCH_TICKET'].includes(effect.value))n.review='OWNER';
        if(effect.value==='DISPATCH_TICKET')n.next='END';
        select(n.id);
      };
      if(['PAUSE_SCHEDULE','DISPATCH_TICKET'].includes(n.effect?.kind)){
        const ticket=n.effect.kind==='DISPATCH_TICKET';
        form.append(make('small',ticket?'仅负责人可批准。终点动作，授予 dispatch_ticket/工单号 后才可发起。':'仅负责人可批准。须绑定当前启用的任务和调度版本。'));
        field(n.effect,'target',ticket?'工单号 · WO- 开头':'调度标识');
        const version=field(n.effect,'version',ticket?'工单版本':'调度版本');
        version.type='number';
        version.min=1;
        version.oninput=()=>{n.effect.version=Number(version.value);};
      } else {
        field(n,'review','复核人（排除发起人）',[['ADMIN','管理员或负责人'],['OWNER','仅负责人']]);
        if(n.effect) form.append(make('small','使用 export_report/工作流标识 授权。审批动作必须填写意见。'));
      }
    }
    if(['APPROVAL','FORMAT','CHECKPOINT'].includes(n.kind)) field(n,'text',n.kind==='FORMAT'?'模板 · 包含 {value}':'提示语');
    field(n,'next',n.kind==='ROUTE'?'默认出口':'下一步',outs);
    form.append(action('删除此节点',()=>{
      if(!confirm('删除节点并断开关联连线？')) return;
      nodes=nodes.filter(x=>x!==n);
      for(const x of nodes) {
        for(const k of ['match','next']) if(x[k]===n.id) x[k]='END';
        if(x.input===n.id) x.input='last';
      }
      if(entry===n.id) entry=nodes[0]?.id;
      select(entry);
    }));
  }
  function edit(item) {
    const graph=item?.config.graph;
    nodes=structuredClone(graph?.nodes||[]);
    entry=graph?.entry;
    for(const [id,v] of Object.entries({flowKey:item?.key,flowVersions:item?refOf(item):'',
      flowName:graph?.name,flowTimeout:graph?.timeoutSeconds||3600,flowWhy:graph?.rationale})) el(id).value=v??'';
    el('flowDisable').hidden=!item || !head(item.key)?.enabled;
    text('flowPins',item?'当前版本 '+refOf(item)+' · 发布会重新锁定应用版本。':'发布时检查所有路径。每张图最多 16 个节点、8 个应用任务。');
    for(const [k,v] of Object.entries(item?.config.releases||{})) el('flowPins').append(make('small',k+' · '+v));
    select(entry);
    board.parentNode.scrollTo(0,0);
  }
  async function load(ref) {
    [history]=await Promise.all([api('/admin/workflows'),refresh()]);
    optionList('flowVersions',[['','新建'],...history.map(h=>[refOf(h),refOf(h)+(h.enabled?'':' · 停用')])]);
    edit(history.find(h=>refOf(h)===ref));
  }
  async function save(enabled) {
    const k=key('flowKey'), latest=head(k);
    if(latest && (!value('flowVersions') || value('flowVersions').split('@')[0]!==k))
      throw Error('标识已存在，请先载入历史版本');
    if(!enabled && (!latest || !confirm('停用全部版本并终止未完成流程？'))) return;
    if(enabled && latest && value('flowVersions')!==refOf(latest) && !confirm('以历史图为基础发布新版本？')) return;
    if(enabled && nodes.reduce((sum,n)=>sum+(n.jobs?.length||0),0)>5 &&
      !confirm('任务超过 5 项。已核对独立性、并发配额和成本，继续发布？')) return;
    const config=enabled?{name:value('flowName'),entry,nodes,timeoutSeconds:Number(value('flowTimeout')),rationale:value('flowWhy')}:latest.config.graph;
    const row=await api('/admin/workflows/'+k,'PUT',{expectedRevision:latest?.revision||0,enabled,config});
    await load(refOf(row));
    notify((enabled?'已发布 ':'已停用 ')+refOf(row));
  }
  for(const [kind,[name,color]] of Object.entries(palette)) {
    const button=action('+ '+name,()=>add(kind));
    button.style.setProperty('--wf',color);
    el('flowPalette').append(button);
  }
  listen(el('flowSample'),'click',()=>{
    edit();
    el('flowName').value='专线故障会审';
    el('flowWhy').value='线路与设备可以独立排查，复核人一起确认结果。';
    for(const kind of ['ROUTE','PARALLEL','APPROVAL','CHECKPOINT','AGENT']) add(kind);
    const [r,fan,,pause,other]=nodes;
    Object.assign(r,{match:fan.id,next:other.id});
    fan.jobs[0].task='排查线路';
    fan.jobs[1].task='检查设备';
    pause.next='END';
    layout();
    select(entry,true);
  });
  listen(el('flowVersions'),'change',()=>edit(history.find(h=>refOf(h)===value('flowVersions'))));
  listen(el('flowNew'),'click',()=>edit());
  listen(el('flowLayout'),'click',layout);
  listen(el('flowSave'),'click',()=>save(true));
  listen(el('flowDisable'),'click',()=>save(false));
  document.addEventListener('keydown',e=>{if(pending && e.key==='Escape') select(selected);});
  return {load};
})();

const loadFlows = (() => {
  const root='/v1/workflow-runs', schedules='/admin/workflow-schedules';
  const active=['READY','RUNNING','APPROVAL','PAUSED'];
  const states={READY:'待派发',RUNNING:'执行中',APPROVAL:'待审批',PAUSED:'已暂停',EXPIRED:'超时',
    COMPLETED:'完成',REJECTED:'已驳回',CANCELLED:'已取消',FAILED:'失败'};
  let choices=[], timers=[], generation=0, timer;
  function showPanel(id) {
    generation++;
    clearTimeout(timer);
    for(const key of ['flowRuns','flowStudio','flowInbox','flowSchedule']) el(key).hidden=key!==id;
  }
  function fields(select,container) {
    const config=choices.find(c=>refOf(c)===value(select));
    el(container).replaceChildren(...(config?.inputs||[]).map(k=>{
      const label=make('label',k), input=make('input');
      input.dataset.field=k;
      label.append(input);
      return label;
    }));
  }
  function payload(message,container) {
    const args=[...el(container).querySelectorAll('input')].filter(x=>x.value.trim());
    return {message:value(message),inputs:Object.fromEntries(args.map(x=>[x.dataset.field,x.value.trim()]))};
  }
  async function list(select,container) {
    choices=await api('/v1/workflows');
    optionList(select,choices.map(c=>[refOf(c),c.name+' · '+refOf(c)]));
    fields(select,container);
  }
  function decide(row,action,note='') {
    return api(root+'/'+row.id+'/decisions','POST',{epoch:row.epoch,action,note});
  }
  function showRecent(rows) {
    el('flowRecent').replaceChildren(...rows.map(r=>action(r.ref+' · '+states[r.status]+' · '+
      new Date(r.created).toLocaleString(),()=>read(r.id))));
  }
  async function read(id) {
    const visit=++generation;
    clearTimeout(timer);
    const [data,rows]=await Promise.all([api(root+'/'+id),api(root)]);
    if(visit!==generation) return;
    showRecent(rows);
    const {execution:r,points,tasks,output,prompt}=data;
    const result=el('flowResult');
    result.replaceChildren(make('h3',r.ref+' · '+states[r.status]),make('small',r.id+' · '+r.cursor+
      ' · 第 '+r.epoch+' 次状态 · 截止 '+new Date(r.due).toLocaleString()));
    for(const p of points) result.append(make('div',p.id+' · '+p.kind+' → '+p.next+
      (p.reviewer?' · '+p.reviewer+' '+(p.note||''):''),'wfStep'));
    for(const t of tasks) result.append(make('small',t.node+' / '+(t.slot+1)+' · '+t.agent+' · '+t.status+
      ' · '+t.calls+' 次模型调用 · '+t.tokens+' token · '+t.runId+(t.failure?' · '+t.failure:'')));
    for(const p of points.filter(p=>p.report)){
      result.append(action('下载批准的报告 · '+p.id,async()=>{
        const report=await api(root+'/'+id+'/reports/'+p.id);
        const link=make('a');
        link.href=URL.createObjectURL(new Blob([report.body],{type:'text/plain;charset=utf-8'}));
        link.download=p.id+'-report.txt';
        link.click();
        setTimeout(()=>URL.revokeObjectURL(link.href),1500);
      }));
    }
    for(const t of tasks.filter(t=>t.status==='completed')){
      result.append(action('查看 '+t.node+' / '+(t.slot+1)+' 外置结果',async e=>{
        const holder=make('div','','stack');
        await loadRunOutputs(holder,t.runId);
        if(!holder.childElementCount) holder.append(make('small','没有可用的外置结果'));
        e.target.replaceWith(holder);
      }));
    }
    if(r.failure) result.append(make('b',r.failure));
    if(prompt) result.append(make('b',prompt));
    if(output) result.append(make('p',output,'wfOut'));
    const buttons=make('div','','actions');
    result.append(buttons);
    if(r.status==='PAUSED') buttons.append(action('恢复执行',async()=>{await decide(r,'RESUME');await read(id);},'primary'));
    if(active.includes(r.status)) {
      buttons.append(action('刷新',()=>read(id)),action('取消执行',async()=>{
        if(!confirm('取消此流程及未结束的分支？')) return;
        await decide(r,'CANCEL');
        await read(id);
      }));
      if(['RUNNING','READY','APPROVAL'].includes(r.status)) timer=setTimeout(()=>{
        if(visit===generation && !el('flows').hidden) read(id).catch(e=>notify(e.message));
      },r.status==='APPROVAL'?4500:1200);
    } else buttons.append(action('清除执行内容',async()=>{
      if(!confirm('清除输入、检查点内容及子任务输出？此操作不可撤销。')) return;
      await api(root+'/'+id,'DELETE');
      await open();
    }));
  }
  async function open() {
    showPanel('flowRuns');
    text('flowResult','选择记录查看步骤与用量。');
    const [rows]=await Promise.all([api(root),list('flowSelect','flowArgs')]);
    showRecent(rows);
    el('flowStart').querySelector('button').disabled=!choices.length;
    if(!choices.length) text('flowResult','当前没有可用工作流。请检查发布状态与全部子应用的权限。');
  }
  let retry;
  listen(el('flowStart'),'submit',async()=>{
    const body=payload('flowMessage','flowArgs'), ref=value('flowSelect');
    const [k,rev]=ref.split('@');
    const signature=JSON.stringify([body,ref]);
    if(retry?.signature!==signature) retry={signature,id:crypto.randomUUID()};
    const r=await api('/v1/workflows/'+k+'/runs?revision='+rev,'POST',body,{'Idempotency-Key':retry.id});
    retry=null;
    await read(r.id);
  });
  async function inbox() {
    showPanel('flowInbox');
    const rows=await api('/admin/workflow-reviews');
    text('flowInbox',rows.length?'':'暂无需要你复核的流程。');
    for(const item of rows) el('flowInbox').append(reviewCard(item,inbox));
  }
  function reviewCard(item,reload) {
    const {execution:r,requestedBy,instruction,material,name,label}=item;
    const box=make('article','','panel stack'), note=make('textarea');
    note.maxLength=600;
    note.placeholder='审批意见，驳回时必填';
    const act=async kind=>{await decide(r,kind,note.value);await reload();};
    const buttons=make('div','','actions');
    buttons.append(action('同意',()=>act('APPROVE'),'primary'),action('驳回',()=>act('REJECT')));
    box.append(make('h3',name+' · '+label),make('small',r.ref+' · '+r.id+' · '+requestedBy+
      ' · 截止 '+new Date(r.due).toLocaleString()),make('b',instruction||'请复核以下材料'),
      make('p',material,'wfOut'),note,buttons);
    return box;
  }
  async function schedule() {
    showPanel('flowSchedule');
    [timers]=await Promise.all([api(schedules),list('flowScheduled','flowCronArgs')]);
    el('flowScheduleList').replaceChildren();
    for(const t of timers) {
      const line=make('div','','row');
      line.append(make('p',t.job_key+' · v'+t.version+' · '+t.flow_ref+' · '+t.cron_expr+' · '+(t.enabled?
        '下次 '+new Date(t.next_at).toLocaleString():'已停用')+' · '+(t.last_result||'尚未执行')+' '+(t.last_run||'')));
      if(t.enabled) line.append(action('停用并清除调度输入',async()=>{
        if(!confirm('停用调度？已开始的流程会继续执行。')) return;
        await api(schedules+'/'+t.job_key+'?version='+t.version,'DELETE');
        await schedule();
      }));
      el('flowScheduleList').append(line);
    }
  }
  listen(el('flowCron'),'submit',async()=>{
    const k=key('flowJob'), old=timers.find(t=>t.job_key===k);
    if(old && !confirm('覆盖同名调度并使用当前身份执行？')) return;
    await api(schedules+'/'+k,'PUT',{expectedVersion:old?.version||0,enabled:true,
      ref:value('flowScheduled'),cron:value('flowExpr'),input:payload('flowScheduledMessage','flowCronArgs')});
    el('flowScheduledMessage').value='';
    await schedule();
  });
  listen(el('flowSelect'),'change',()=>fields('flowSelect','flowArgs'));
  listen(el('flowScheduled'),'change',()=>fields('flowScheduled','flowCronArgs'));
  listen(el('flowOpen'),'click',open);
  listen(el('flowDesign'),'click',async()=>{showPanel('flowStudio');await flowEditor.load();});
  listen(el('flowReview'),'click',inbox);
  listen(el('flowTimer'),'click',schedule);
  return Object.assign(open,{reviewCard});
})();
