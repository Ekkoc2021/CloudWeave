'use strict';

// This module has no approve/publish path. POST only the chosen job IDs and declarative settings.
function renderEvaluationInsights({details,jobs,suite,data,metrics}) {
  document.getElementById('evInsights')?.remove();
  const current=details.job;
  if (current.status!=='COMPLETED' || !details.report) return;
  const names=new Map(metrics || []);
  for (const row of details.report.metrics) if (!names.has(row.key)) names.set(row.key,row.key);
  const peers=jobs.filter(other=>other.status==='COMPLETED' && current.id!==other.id &&
    (other.external?.adapter||'')===(current.external?.adapter||'') && other.suiteId===current.suiteId && other.mode===current.mode &&
    other.judgeKey===current.judgeKey && other.judgeReleaseId===current.judgeReleaseId);
  const host=make('details');
  host.id='evInsights';
  const box=make('div','','stack'), result=make('div','','stack');
  result.id='evTrendResult';
  const hint=make('small','');
  hint.setAttribute('role','status');
  let revision=0;
  function invalidate() {
    revision++;
    hint.textContent='';
    result.replaceChildren();
  }
  function button(label,fn) {
    const b=make('button',label);
    b.type='button';
    b.addEventListener('click',()=>{try{ fn(); }catch(e){ hint.textContent=e.message; }});
    return b;
  }
  function input(value,type='text') {
    const e=make('input');
    e.type=type;
    e.value=String(value);
    if(type==='number') { e.min='0'; e.max='1'; e.step='any'; }
    else e.maxLength=32;
    return e;
  }
  function field(title,control) {
    const label=make('label',title);
    label.append(control);
    return label;
  }
  function select(items,value) {
    const e=make('select');
    for(const [k,v] of items) e.add(new Option(v,k));
    e.value=value;
    return e;
  }
  const label=j=>j.name+' · '+j.id.slice(0,8)+' · '+new Date(j.finishedAt).toLocaleString('zh-CN');
  host.append(make('summary','复合指标与多批趋势 · 辅助分析'),box);
  box.append(make('p','仅分析同版题集、同一采集模式和裁判版本的已完成任务。按完成时间排序，先核对模型、应用版本和取证条件。分析不会改变原门禁或记录评审。','evCue'));
  const list=make('div','','evList');
  for(const job of [current,...peers]) {
    const pick=make('input');
    pick.type='checkbox';
    pick.value=job.id;
    pick.checked=job===current;
    pick.disabled=job===current;
    const row=make('label');
    row.append(pick,document.createTextNode(' '+label(job)));
    list.append(row);
  }
  list.id='evTrendJobs';
  box.append(make('b','比较批次 · 含当前任务，最多 12 批'),list);
  if (!peers.length) box.append(make('small','尚无可比较的其他批次。可以先做单批判断，或载入更多历史任务后再比较。'));
  const min=input(suite?.policy.minScore??.8,'number');
  const drop=input(suite?.policy.maxDrop??.05,'number');
  const metric=select(names,'task');
  min.id='evTrendMin';
  drop.id='evTrendDrop';
  metric.id='evTrendMetric';
  const controls=make('div','','evLimits');
  controls.append(field('趋势指标',metric),field('最低分',min),field('最大绝对降幅',drop));
  box.append(controls,make('small','取值为 0–1。与上批、首批分别按同题号配对。降幅 0.05 表示 5 个百分点，恰好等于门槛不告警。'));

  const root=input('quality'), nodes=make('div','','stack');
  root.id='evDecisionRoot';
  nodes.id='evDecisionNodes';
  const logical=[['SCORE','指标达到阈值'],['ALL','全部满足'],['ANY','至少一个满足']];
  const readers=new Map();
  function addNode(node) {
    if (readers.size>=24) throw Error('决策图最多 24 个节点。');
    const row=make('div','','evLimits');
    const id=input(node.id), op=select(logical,node.op);
    const m=select(names,node.metric??'task'), threshold=input(node.threshold??.8,'number');
    const inputs=input((node.inputs||[]).join(','));
    inputs.maxLength=210;
    const lhs=field('指标',m), rhs=field('阈值',threshold);
    const deps=field('子节点标识，逗号分隔',inputs);
    const update=()=>{
      lhs.hidden=rhs.hidden=op.value!=='SCORE';
      deps.hidden=op.value==='SCORE';
    };
    op.addEventListener('change',update);
    update();
    row.append(field('节点标识',id),field('运算',op),lhs,rhs,deps,
      button('删除节点',()=>{invalidate();readers.delete(row);row.remove();}));
    readers.set(row,()=>op.value==='SCORE' ?
      {id:id.value.trim(),op:op.value,metric:m.value,threshold:threshold.valueAsNumber} :
      {id:id.value.trim(),op:op.value,inputs:inputs.value.split(/[,，]/).map(x=>x.trim())});
    nodes.append(row);
    invalidate();
  }
  function validGraph(graph) {
    const id=x=>typeof x==='string'&&/^[A-Za-z][A-Za-z0-9_-]{0,31}$/.test(x);
    if(!id(graph?.root) || !Array.isArray(graph.nodes) || !graph.nodes.length ||
      graph.nodes.length>24) throw Error('请填写根标识与 1–24 个节点。');
    const seen=new Set();
    for(const n of graph.nodes) {
      if(!id(n?.id) || seen.has(n.id)) throw Error('节点标识须唯一，以英文字母开头，最长 32 位。');
      seen.add(n.id);
      if(n.op==='SCORE') {
        if(!names.has(n.metric)||!Number.isFinite(n.threshold)||n.threshold<=0||n.threshold>1||
          (n.inputs!=null && (!Array.isArray(n.inputs)||n.inputs.length)))
          throw Error('指标节点需指定已知指标和大于 0 且不超过 1 的阈值。');
      } else if(!['ALL','ANY'].includes(n.op)||n.metric!=null||n.threshold!=null||
          !Array.isArray(n.inputs)||n.inputs.length<2||n.inputs.length>6||
          !n.inputs.every(id)||new Set(n.inputs).size!==n.inputs.length)
        throw Error('组合节点使用 ALL 或 ANY，须有 2–6 个不同子节点。');
    }
    return graph;
  }
  function install(graph) {
    validGraph(graph);
    root.value=graph.root;
    nodes.replaceChildren();
    readers.clear();
    graph.nodes.forEach(addNode);
  }
  function preset() {
    install({root:'quality',nodes:[
      {id:'execute',op:'SCORE',metric:'execution',threshold:1},
      {id:'answer',op:'SCORE',metric:'task',threshold:suite?.policy.minScore??.8},
      {id:'quality',op:'ALL',inputs:['execute','answer']}
    ]});
  }
  function graph() {
    return validGraph({root:root.value.trim(),nodes:Array.from(readers.values(),read=>read())});
  }
  const edits=make('div','','actions');
  edits.append(button('添加指标',()=>addNode({id:'',op:'SCORE'})),
    button('添加组合',()=>addNode({id:'',op:'ALL'})),button('恢复示例图',preset));
  preset();
  const transfer=make('details');
  const json=make('textarea');
  json.rows=7;
  json.id='evDecisionJson';
  json.maxLength=16384;
  const files=make('div','','actions');
  files.append(button('读取当前图',()=>{json.value=JSON.stringify(graph(),null,2);}),
    button('导入图到表单',()=>{
      let parsed;
      try{parsed=JSON.parse(json.value);}catch{throw Error('请粘贴有效的决策图 JSON。');}
      install(parsed);
      hint.textContent='已导入表单。运行分析时由服务端检查引用、环与深度。';
    }),button('下载当前图',()=>{
      const url=URL.createObjectURL(new Blob([JSON.stringify(graph(),null,2)],{type:'application/json'}));
      const link=make('a');link.href=url;link.download='evaluation-graph.json';link.click();
      setTimeout(()=>URL.revokeObjectURL(url),1000);
    }));
  transfer.append(make('summary','复用决策图 JSON'),field('粘贴图或读取当前表单，导入将替换表单',json),files);
  box.append(make('h3','复合指标决策图'),
    make('small','叶子用整批均分判定，要求全题可测。任何分支缺测都会向上传递，即使另一个分支通过。图最多 6 层、24 个节点，不单独存储。'),
    field('根节点标识',root),nodes,edits,transfer);

  function displayTable(headers,rows) {
    const outer=make('div','','evTable'), table=make('table');
    const head=table.createTHead().insertRow();
    for(const header of headers) head.append(make('th',header));
    const body=table.createTBody();
    for(const fields of rows) {
      const row=body.insertRow();
      for(const cell of fields) row.append(make('td',String(cell)));
    }
    outer.append(table);
    return outer;
  }
  const stateName={PASS:'满足',FAIL:'未满足',MISSING:'缺测'};
  const grade=n=>n==null?'缺测':String(+n.toFixed(4));
  const change=d=>!d?'—':(d.delta>0?'+':'')+grade(d.delta)+' / '+d.paired+' 题';
  function explain(series) {
    if(series.advisoryOnly!==true) throw Error('辅助分析响应无效。');
    const labels=new Map([current,...peers].map(j=>[j.id,label(j)]));
    const points=series.points;
    result.replaceChildren(make('p',names.get(series.metric)+' · '+points.length+' 批，'+
      points.filter(p=>p.alerts.length).length+' 批有提醒。本次分析没有改变任何评审结论。','evCue'));
    result.append(displayTable(['完成批次','原门禁','复合条件','均分 · 实测','较上批 / 配对','较首批 / 配对','P95 毫秒','费用（元）'],
      points.map(p=>[labels.get(p.job),p.reportPassed?'通过':'未过',stateName[p.decision.state],
        grade(p.score)+' · '+p.measured+'/'+p.total,change(p.previous),change(p.first),p.p95Ms,
        p.costNano==null?'未知':p.costNano/1e9])));
    for(const [i,p] of points.entries()) {
      const trace=make('details');
      trace.open=p.job===current.id;
      trace.append(make('summary',labels.get(p.job)+' · '+(p.alerts.length?p.alerts.length+' 项提醒':'逐节点解释')));
      for(const msg of p.alerts) trace.append(make('p',msg,'evFlag'));
      for(const [source,d] of [['上批',p.previous],['首批',i>1?p.first:null]]) {
        if(!d) continue;
        trace.append(make('p','较'+source+'的配对均分 '+grade(d.before)+' → '+grade(d.after)+
          '，下降题号 '+(d.regressions.join('、')||'无')+'，不再可测 '+(d.missing.join('、')||'无')));
      }
      trace.append(displayTable(['标识','运算','状态','分值','依据'],p.decision.steps.map(s=>[
        s.id+(s.id===p.decision.root?' · 根':''),s.op,stateName[s.state],
        s.op==='SCORE'?grade(s.score):'—',s.reason])));
      result.append(trace);
    }
  }
  const run=make('button','运行辅助分析','primary');
  run.id='evAnalyze';
  run.type='button';
  run.addEventListener('click',async()=>{
    invalidate();
    const mark=revision;
    try {
      const selected=Array.from(list.querySelectorAll('input:checked'),c=>c.value);
      if(!selected.length || selected.length>12) throw Error('最多选择 12 个批次。');
      if(!(min.valueAsNumber>0 && min.valueAsNumber<=1 && drop.valueAsNumber>=0 && drop.valueAsNumber<=1))
        throw Error('请检查最低分与最大降幅。');
      const body={jobs:selected,graph:graph(),metric:metric.value,minScore:min.valueAsNumber,maxDrop:drop.valueAsNumber};
      run.disabled=true;
      hint.textContent='正在核对批次与决策图…';
      const analysis=await data('/insights','POST',body);
      if(!host.isConnected || mark!==revision) return;
      hint.textContent='';
      explain(analysis);
    } catch(e) {
      if(host.isConnected && mark===revision) hint.textContent=e.message;
    } finally { run.disabled=false; }
  });
  box.addEventListener('input',invalidate);
  box.append(run,hint,result);
  document.getElementById('evResults').append(host);
}
