'use strict';
(() => {
  const root='/admin/evaluations/probes', tab=el('evProbes'), form=el('evProbeForm');
  const recent=el('evProbeRecent'), box=el('evProbeResult'), kinds=el('evProbeKind');
  let modules=[], epoch=0, timer, pending;
  const visible=n=>n===epoch&&!tab.hidden&&!el('evaluations').hidden;
  const pretty=obj=>JSON.stringify(obj,null,2);
  const title=key=>modules.find(m=>m.kind===key)?.title||key;
  function example(){
    const item=modules.find(m=>m.kind===kinds.value);
    el('evProbeConsent').checked=false;
    el('evProbeInput').value=item?pretty(item.example):'';
    el('evProbeHint').textContent=item?.hint||'当前未开启独立研判，请联系管理员。';
    el('evProbeJob').value='';
  }
  async function show(id,n){
    clearTimeout(timer);
    const row=await api(root+'/'+id);
    if(!visible(n))return;
    const state={QUEUED:'排队中',RUNNING:'研判中',INVALID_OUTPUT:'输出未通过校验，请人工复查',FAILED:'调用失败或已取消',
      DONE:row.assessment?.passed?'符合本项标准':'需要复查'};
    box.replaceChildren(make('h3',title(row.kind)+' · '+state[row.status]),
      make('small','研判 '+id+' ｜ 运行 '+row.runId+' ｜ 裁判版本 '+row.releaseId));
    if(row.status==='RUNNING'||row.status==='QUEUED'){
      timer=setTimeout(()=>show(id,n).catch(e=>notify(e.message)),1200);
    }
    if(row.assessment){
      for(const reason of row.assessment.findings)box.append(make('div',reason,'evCue'));
      box.append(make('pre',pretty(row.assessment.metrics)),make('pre',pretty(row.assessment.detail)));
    }
  }
  async function history(n){
    const rows=await api(root);
    if(!visible(n))return;
    recent.replaceChildren();
    for(const row of rows){
      const button=make('button',title(row.kind)+' · '+new Date(row.createdAt).toLocaleString()+' · '+row.id);
      listen(button,'click',()=>show(row.id,++epoch));
      recent.append(button);
    }
  }
  async function load(){
    const n=++epoch;
    clearTimeout(timer);
    modules=[];pending=null;
    form.reset();form.inert=true;
    for(const node of [recent,box,kinds])node.replaceChildren();
    if(!visible(n))return;
    const choices=await api(root+'/modules');
    if(!visible(n))return;
    modules=choices;
    for(const m of modules)kinds.add(new Option(m.title,m.kind));
    form.inert=false;
    el('evProbeSubmit').disabled=!modules.length;
    example();
    await history(n);
  }
  listen(el('evProbeExample'),'click',example);
  kinds.onchange=example;
  listen(form,'submit',async()=>{
    const n=epoch;
    const job=value('evProbeJob');
    const body={kind:kinds.value,judgeKey:value('evProbeJudge'),input:JSON.parse(value('evProbeInput')),
      jobs:job?[job]:[],consent:el('evProbeConsent').checked};
    const signature=JSON.stringify(body);
    if(pending?.signature!==signature)pending={signature,key:crypto.randomUUID()};
    form.inert=true;
    try{
      const receipt=await api(root,'POST',body,{'Idempotency-Key':pending.key});
      if(!visible(n))return;
      pending=null;el('evProbeConsent').checked=false;
      await history(n);
      if(visible(n))await show(receipt.id,++epoch);
    }finally{if(!tab.hidden)form.inert=false;}
  });
  const watch=new MutationObserver(()=>load().catch(e=>notify(e.message)));
  for(const node of [tab,el('evaluations')])watch.observe(node,{attributes:true,attributeFilter:['hidden']});
})();
