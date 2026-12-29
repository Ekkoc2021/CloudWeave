'use strict';

(() => {
  const tab=el('evStudies'), form=el('studyForm'), input=el('studyInput');
  const root='/admin/evaluations', read=(path)=>api(root+path);
  const selected=()=>catalog.find(m=>m.kind===value('studyKind'));
  let catalog=[], candidates=[], chosen=[], report, epoch=0;
  const current=seq=>seq===epoch && !tab.hidden && !el('evaluations').hidden;
  const json=obj=>JSON.stringify(obj,null,2);
  const labels={factor:'对照变量',minGain:'最小综合收益',maxRounds:'候选轮次上限',maxCostNano:'复盘预算上限（nano）',
    quality:'质量权重',cost:'成本权重',latency:'时延权重',seed:'抽样种子',similarity:'向量相似阈值',vectorModel:'向量版本',
    passAt:'通过分',minKappa:'最低一致系数 κ',maxFalsePass:'误放上限',maxFalseReject:'误杀上限',
    maxPosition:'位置偏差上限',maxSelfGap:'同源分差上限',useUpper95:'使用 95% 上界',
    low:'低风险配额',medium:'中风险配额',high:'高风险配额',k:'重复次数',minCases:'最少独立题号',minConsistent:'最低全部通过率',
    maxTokensPerSuccess:'每次成功 Token 上限',maxCostPerSuccessNano:'每次成功费用上限（nano）',
    minDetection:'最低检出率',minAccuracy:'最低事实准确率',maxClarifications:'最多澄清次数',
    patience:'用户耐心',minRecallGap:'最短记忆间隔',shouldTransfer:'应转人工',asOf:'证据核对日期'};
  const describe=j=>[j.name,j.mode,j.agentKey||j.external?.alias||'文件',j.id].join(' · ');
  const showNumber=x=>Number.isInteger(x)?String(x):Number(x.toFixed(5)).toString();
  function reset(){
    report=null;
    el('studyExport').hidden=el('studyResult').hidden=true;
    el('studyResult').replaceChildren();
  }
  function clear(){
    ++epoch;
    catalog=[]; candidates=[]; chosen=[]; reset();
    input.value=el('studyFile').value='';
    for(const key of ['studyKind','studyJob','studyHistory','studyChosen','studySettings','studyHint','studyRollup']) el(key).replaceChildren();
  }
  function parse(){
    if(new Blob([input.value]).size>1048576) throw Error('请拆分输入，单次总请求不得超过 1 MiB');
    const data=JSON.parse(input.value);
    if(!data||Array.isArray(data)||typeof data!=='object') throw Error('请填写 JSON 对象');
    return data;
  }
  // A single source of truth. JSON edits replace generated scalar controls.
  function controls(){
    const box=el('studySettings');box.replaceChildren();
    let config;
    try {config=parse();} catch {return;}
    const groups=[config];
    for(const key of ['quota','policy']) {
      if(config[key] && typeof config[key]==='object' && !Array.isArray(config[key]))groups.push(config[key]);
    }
    if(Array.isArray(config.routes)) {
      for(const route of config.routes)if(route && typeof route==='object')groups.push(route);
    }
    for(const group of groups)for(const [key,x] of Object.entries(group)){
      const numeric=typeof x==='number', flag=typeof x==='boolean';
      if(!numeric&&!flag&&!labels[key])continue;
      const label=make('label',(group.business?group.business+' · ':'')+(labels[key]||key));
      const widget=make('input'); widget.type=flag?'checkbox':numeric||x===null?'number':'text';
      if(flag)widget.checked=x;else {widget.value=x??'';widget.step='any';}
      widget.addEventListener('input',()=>{
        if(flag)group[key]=widget.checked;
        else if(widget.type==='number')group[key]=widget.value===''?null:Number(widget.value);
        else group[key]=widget.value;
        input.value=json(config);reset();
      });
      label.append(widget);box.append(label);
    }
  }
  function drawChosen(){
    reset();
    const box=el('studyChosen'); box.replaceChildren();
    chosen.forEach((job,i)=>{
      const row=make('div','','actions');
      row.append(make('small',(i+1)+' · '+describe(job)),action('移除',()=>{chosen.splice(i,1);drawChosen();}));
      box.append(row);
    });
  }
  function example(){
    const mod=selected(); if(!mod)return;
    chosen=[];drawChosen();
    input.value=json(mod.example);text('studyHint',mod.hint);
    el('studyFile').value='';
    controls();
  }
  function populate(rows){
    candidates.push(...rows);
    for(const j of rows.filter(j=>j.status==='COMPLETED'))el('studyJob').add(new Option(describe(j),j.id));
    el('studyMore').hidden=rows.length<100;
  }
  async function history(seq) {
    const rows=await read('/studies');
    if(!current(seq))return;
    const box=el('studyHistory');box.replaceChildren();
    for(const r of rows){
      const title=catalog.find(x=>x.kind===r.kind)?.title||r.kind;
      const d=make('details');
      d.append(make('summary',[new Date(r.createdAt).toLocaleString(),title,r.passed?'符合':'需复查'].join(' · ')),
        make('pre',json({id:r.id,metrics:r.metrics,jobs:r.jobs})));
      box.append(d);
    }
    if(!rows.length)box.append(make('p','尚未执行专项分析'));
  }
  async function load(){
    clear();
    if(!current(epoch))return;
    const seq=epoch;
    try {
      const [modules,jobs]=await Promise.all([read('/studies/modules'),read('/jobs')]);
      if(!current(seq))return;
      catalog=modules;
      for(const m of catalog)el('studyKind').add(new Option(m.phase+' · '+m.title,m.kind));
      populate(jobs);example();await history(seq);
    }catch(e){if(current(seq))notify(e.message);}
  }
  listen(el('studyRollupOpen'),'click',async()=>{
    const n=epoch, data=await read('/studies/archive');
    if(!current(n))return;
    const box=el('studyRollup');
    box.replaceChildren(make('p',data.enabled
      ?'专项摘要保留 '+data.hotDays+' 天，之后仅保留 UTC 月度统计 '+data.coldMonths+' 个月。'
      :'专项月报自动归档未启用。'));
    box.append(make('small','仅含本人授权范围，最多列出最近 240 项。原始评测、研判、审计与计量另行保管。'));
    for(const row of data.buckets)box.append(make('p',row.month.slice(0,7)+' · '+row.kind+' · 通过 '+row.passed+' / '+row.total));
  });
  const watch=new MutationObserver(load);
  for(const node of [tab,el('evaluations')])watch.observe(node,{attributes:true,attributeFilter:['hidden']});
  el('studyKind').onchange=example;
  listen(el('studyExample'),'click',example);
  listen(el('studyFormat'),'click',()=>{input.value=json(parse());controls();});
  listen(el('studyReset'),'click',()=>{chosen=[];drawChosen();});
  listen(el('studyAdd'),'click',()=>{
    const j=candidates.find(x=>x.id===value('studyJob'));
    if(!j||chosen.length>=24||chosen.some(x=>x.id===j.id))throw Error('需要不同的完成批次，最多 24 个');
    chosen.push(j);drawChosen();
  });
  listen(el('studyMore'),'click',async()=>{
    const seq=epoch, rows=await read('/jobs?offset='+candidates.length);
    if(current(seq))populate(rows);
  });
  input.oninput=()=>{controls();reset();};
  listen(el('studyFile'),'change',async()=>{
    const file=el('studyFile').files[0],seq=epoch;
    if(!file)return;
    if(file.size>1048576)throw Error('文件超过 1 MiB');
    const raw=await file.text();
    if(!current(seq)||file!==el('studyFile').files[0])return;
    input.value=raw;reset();controls();parse();
  });
  listen(form,'submit',async()=>{
    const seq=epoch;
    const body={kind:value('studyKind'),jobs:chosen.map(j=>j.id),input:parse()};
    form.inert=true;reset();
    try{
      const result=await api(root+'/studies','POST',body);
      if(!current(seq))return;
      report={...result,kind:body.kind,jobs:body.jobs};
      const box=el('studyResult'),a=report.assessment, cards=make('div','','evLimits');
      box.hidden=el('studyExport').hidden=false;
      box.append(make('h3',a.passed?'符合本项标准':'需要复查'),make('small','辅助评测 · '+report.id));
      for(const [k,v] of Object.entries(a.metrics)){
        const cell=make('div','','evNumber');
        cell.append(make('small',k),make('strong',showNumber(v)));cards.append(cell);
      }
      box.append(cards);
      for(const reason of a.findings)box.append(make('div',reason,'evCue'));
      const detail=make('details');detail.append(make('summary','查看依据与逐项结果'),make('pre',json(a.detail)));
      box.append(detail);box.scrollIntoView({block:'nearest'});
      await history(seq);
    }finally{form.inert=false;}
  });
  listen(el('studyExport'),'click',()=>{
    if(!report)return;
    const url=URL.createObjectURL(new Blob([json(report)],{type:'application/json'}));
    const a=make('a');a.href=url;a.download='study-'+report.id+'.json';a.click();setTimeout(()=>URL.revokeObjectURL(url),1500);
  });
})();
