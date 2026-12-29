'use strict';
(() => {
  const root='/admin/evaluations/blind', tab=el('evBlind'), task=el('evBallotTask'), list=el('evBallotList');
  const roles={OWNER:'发起人',READER:'评审',ARBITER:'仲裁'};
  const states={OPEN:'独立评审',ARBITRATION:'仲裁中',CLOSED:'已完成',CANCELLED:'已撤销'};
  let epoch=0, offset=0;
  const visible=n=>n===epoch&&!tab.hidden&&!el('evaluations').hidden;
  async function load(more=false){
    const n=++epoch;
    task.replaceChildren();
    if(!more){offset=0;list.replaceChildren();}
    el('evBallotIdentity').textContent='';
    if(!visible(n))return;
    el('evBallotIdentity').textContent='我的标识　'+me.user+' ｜ client　'+me.client+'　仅向发起人提供这两项，切勿分享令牌。';
    const page=await api(root+'?offset='+offset);
    if(!visible(n))return;
    for(const row of page){
      const button=make('button',[roles[row.role],states[row.state],row.id,row.submitted?'已交卷':''].join(' · '));
      button.disabled=row.role!=='OWNER' && (row.submitted||['CANCELLED','CLOSED'].includes(row.state));
      listen(button,'click',()=>open(row.id));
      list.append(button);
    }
    offset+=page.length;
    el('evBallotMore').hidden=page.length<50;
    if(!offset)list.append(make('small','当前没有盲标任务'));
  }
  async function open(id){
    const n=++epoch,path=root+'/'+id;
    task.replaceChildren();
    const view=await api(path);
    if(!visible(n))return;
    task.append(make('h3',states[view.state]+' · 通过分 '+view.policy.passAt+' · 可容忍分差 '+view.policy.maxGap));
    if(view.source){
      task.append(make('small','回放 '+view.source));
      if(view.report){
        const r=view.report;
        task.append(make('p','共 '+r.cases+' 题，仲裁 '+r.disputed+' 题。完全一致率 '+(100*r.exactAgreement).toFixed(1)+'%，通过判断一致率 '+(100*r.passAgreement).toFixed(1)+'%，平均绝对分差 '+r.meanAbsoluteGap.toFixed(2)));
        for(const q of r.results)task.append(make('div',q.caseId+' ｜ '+q.left+' / '+q.right+' ｜ 仲裁 '+(q.arbiter??'无')+' ｜ '+q.score+' 分 '+(q.pass?'通过':'未通过'),'evCue'));
      }else if(view.state!=='CANCELLED'){
        const b=make('button','撤销分配');
        listen(b,'click',async()=>{
          if(!confirm('确定撤销？未完成的评审将停止。'))return;
          await api(path+'/cancel','POST',{});
          if(visible(n))await load();
        });
        task.append(b);
      }
      return;
    }
    const form=make('form','','stack');
    form.append(make('p','1 错误 · 2 重大遗漏 · 3 部分符合 · 4 基本符合 · 5 完全符合。只按题意与业务规范打分；材料不足时联系发起人撤销。'));
    const inputs=view.items.map((q,i)=>{
      const select=make('select'),label=make('label',(i+1)+'　'+q.question);
      select.add(new Option('请选择分数',''));
      for(let j=1;j<=5;j++)select.add(new Option(String(j),j));
      select.required=true;
      label.append(make('p',q.answer),select);
      form.append(label);
      return {ticket:q.ticket,select};
    });
    form.append(make('button','交卷并锁定'));
    listen(form,'submit',async()=>{
      if(!visible(n))return;
      await api(path+'/vote','POST',{marks:inputs.map(x=>({ticket:x.ticket,score:Number(x.select.value)}))});
      if(visible(n))await load();
    });
    task.append(form);
  }
  listen(el('evBallotStart'),'submit',async()=>{
    const n=epoch;
    await api(root,'POST',{jobId:value('evBallotJob'),consent:el('evBallotConsent').checked,
      readers:[0,1,2].map(i=>({user:value('evBallotName'+i),client:value('evBallotGrant'+i)})),
      policy:{passAt:Number(value('evBallotPass')),maxGap:Number(value('evBallotGap'))}});
    if(visible(n)){el('evBallotStart').reset();await load();}
  });
  listen(el('evBallotMore'),'click',()=>load(true));
  listen(el('evBallotRefresh'),'click',()=>load());
  const watcher=new MutationObserver(()=>{
    el('evBallotStart').reset();
    load().catch(e=>notify(e.message));
  });
  for(const node of [tab,el('evaluations')])watcher.observe(node,{attributes:true,attributeFilter:['hidden']});
})();
