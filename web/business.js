'use strict';

const business = {recipes:[], heat:[], load:0};
const heatPath = () => '/admin/heat/'+key('heatKb');

function recipeFields(){
  const kb=['FIBER','POLICY'].includes(value('recipe'));
  el('recipeKbField').hidden=!kb;
  el('recipeKb').required=kb;
  text('recipeTip',kb?'请选择已建库的授权资料，模板将生成知识问答草稿。':
    value('recipe')==='HANDOVER'?'使用近期对话生成交接要点。':'复制选定版本，资源引用可在草稿中调整。');
}
function recipeOptions(){
  const rows=business.recipes;
  optionList('recipe',[['FIBER','专线故障排查'],['POLICY','资费政策问答'],['HANDOVER','值班交接'],
    ...rows.filter(x=>x.enabled).map(x=>[refOf(x),refOf(x)+' · '+x.config.spec.name])]);
  recipeFields();
  const list=el('recipeList');
  list.replaceChildren();
  for(const x of rows.filter(x=>x.revision===x.head)){
    const row=make('div','','row');
    row.append(make('span',refOf(x)+' · '+x.config.source+(x.enabled?'':' · 已停用')));
    row.append(action('更新',()=>{el('recipeKey').value=x.key;}));
    if(x.enabled)row.append(action('停用',async()=>{
      if(!confirm('停用 '+x.key+' 的所有版本？已创建的草稿仍保留。'))return;
      await api('/admin/templates/'+x.key,'PUT',{expectedRevision:x.head,enabled:false,
        source:x.config.source,release:x.config.release});
      await loadBusiness();
    }));
    list.append(row);
  }
}

async function showHeat(){
  const visit=++business.load;
  const kb=value('heatKb');
  const row=business.heat.find(r=>r.kb===kb);
  el('heatEnabled').checked=!!row?.enabled;
  el('heatNow').disabled=!row?.enabled;
  el('heatCron').value=row?.config.cron||'0 */15 * * * *';
  el('heatHours').value=row?.config.hours??24;
  el('heatTop').value=row?.config.topN??10;
  el('heatSummaryChars').value=row?.config.summaryChars??0;
  el('heatChars').value=row?.config.previewChars??120;
  text('heatLabel',row?'v'+row.revision+' · '+(row.refreshedAt?'上次刷新 '+dateLabel(row.refreshedAt):'暂无快照'):'尚未启用。停用将清除统计和节选。');
  const list=el('hotList');
  list.replaceChildren();
  if(!row?.enabled)return;
  const items=await api(heatPath());
  if(visit!==business.load)return;
  for(const item of items){
    const card=make('div','','stack');
    card.append(make('strong',item.hits+' 次 · '+item.title+' / '+item.locator+' · v'+item.revision));
    if(item.summary)card.append(make('strong','原文摘要 · '+item.summary));
    if(item.preview)card.append(make('small',item.preview));
    list.append(card);
  }
  if(!items.length)list.append(make('small','暂无命中。新统计在刷新后显示。'));
}
async function loadBusiness(){
  const selected=value('heatKb');
  await Promise.all([refresh(),loadIndexes()]);
  [business.recipes,business.heat]=await Promise.all([api('/admin/templates'),api('/admin/heat')]);
  optionList('recipeSource',apps.map(x=>[x.agentKey,x.name+' · '+x.agentKey]));
  const choices=indexes.map(x=>[x.kb,x.kb]);
  optionList('recipeKb',choices);
  optionList('heatKb',choices,indexes.some(x=>x.kb===selected)?selected:null);
  recipeOptions();
  await Promise.all([showHeat(),loadDispatches(),loadInquiry()]);
}
async function loadInquiry(){
  el('inquiryPanel').hidden=true;
  el('inquiryPanel').reset();
  text('inquiryResult','');
  if(me.role!=='OWNER')return;
  const capability=await api('/admin/ticket-inquiries');
  el('inquiryPanel').hidden=!capability.enabled;
}
listen(el('inquiryPanel'),'submit',async()=>{
  text('inquiryResult','');
  const ticket=value('inquiryNumber');
  if(!/^WO-[A-Z0-9-]{1,60}$/.test(ticket))throw Error('请输入获准查证的工单号');
  const item=await api('/admin/ticket-inquiries/'+encodeURIComponent(ticket));
  if(ticket===value('inquiryNumber')){
    const labels={OPEN:'待派单',DISPATCHED:'已派单',ACCEPTED:'已接单',CLOSED:'已结单',CANCELLED:'已取消'};
    text('inquiryResult',item.ticket+' · '+labels[item.state]+' · v'+item.version);
  }
});
el('inquiryNumber').addEventListener('input',()=>text('inquiryResult',''));
async function loadDispatches(){
  el('dispatchPanel').hidden=me.role!=='OWNER';
  const list=el('dispatchList');
  list.replaceChildren();
  if(me.role!=='OWNER')return;
  const states={READY:'排队中',SENDING:'派发中',VERIFY:'查证派单',APPLIED:'已派单',
    UNDO_READY:'等待补偿',UNDOING:'补偿中',VERIFY_UNDO:'查证补偿',COMPENSATED:'已撤销',BLOCKED:'已拦截',MANUAL:'人工核对'};
  for(const item of await api('/admin/dispatches')){
    const row=make('article','','stack');
    row.append(make('strong',item.ticket+' v'+item.expected+' · '+states[item.state]),
      make('small',dateLabel(item.approvals_at)+' · 审批 '+item.reviewer+' · 动作 '+item.id+' · '+(item.detail||'等待回执')));
    const history=make('div','','stack');
    row.append(action('操作记录',async()=>{
      const decisions=await api('/admin/dispatches/'+item.id+'/decisions');
      history.replaceChildren(...decisions.map(d=>make('small',dateLabel(d.created_at)+' · '+d.actor+' · '+d.operation+' · '+d.reason)));
      if(!decisions.length)history.append(make('small','还没有补偿或复核记录'));
    }),history);
    if(item.reason)row.append(make('small','撤销申请 '+item.undo_by+' · '+item.reason));
    if(['APPLIED','MANUAL'].includes(item.state)){
      const undo=item.state==='APPLIED', label=undo?'申请撤销派单':'再次查证';
      row.append(action(label,async()=>{
        const reason=prompt(item.ticket+' · '+label+'，请填写原因');
        if(!reason?.trim())return;
        await api('/admin/dispatches/'+item.id+(undo?'/compensate':'/verify'),'POST',{reason,version:item.version});
        await loadDispatches();
      }));
    }
    list.append(row);
  }
  if(!list.children.length)list.append(make('small','还没有通过审批的派单。'));
}

listen(el('businessReload'),'click',loadBusiness);
listen(el('recipe'),'change',recipeFields);
listen(el('createAssistant'),'submit',async()=>{
  const source=value('recipe'), target=key('recipeTarget');
  const payload={target,name:value('recipeName'),line:value('recipeLine')};
  if(source.includes('@'))payload.ref=source;
  else payload.preset=source;
  if(!el('recipeKbField').hidden)payload.knowledgeBase=key('recipeKb');
  await api('/admin/templates/apply','POST',payload);
  await edit(target);
  notify('草稿已创建，请核对模型、权限与资源引用后发布');
});
listen(el('saveRecipe'),'submit',async()=>{
  const source=key('recipeSource'), name=key('recipeKey');
  const release=(await api('/admin/agents/'+source)).activeId;
  const expectedRevision=business.recipes.find(x=>x.key===name)?.head||0;
  if(!confirm('将 '+source+' 当前发布版 '+release+' 保存为 '+name+'@'+(expectedRevision+1)+'？'))return;
  await api('/admin/templates/'+name,'PUT',{expectedRevision,enabled:true,source,release});
  await loadBusiness();
});
listen(el('heatKb'),'change',showHeat);
listen(el('heatForm'),'submit',async()=>{
  const row=business.heat.find(x=>x.kb===value('heatKb'));
  const enabled=el('heatEnabled').checked;
  if(!enabled&&!confirm('关闭本库热区并清除统计与节选？'))return;
  const config={cron:value('heatCron'),hours:+value('heatHours'),topN:+value('heatTop'),previewChars:+value('heatChars'),summaryChars:+value('heatSummaryChars')};
  await api(heatPath(),'PUT',{config,enabled,expectedRevision:row?.revision||0});
  await loadBusiness();
  notify('策略已保存');
});
listen(el('heatNow'),'click',async()=>{
  await api(heatPath()+'/refresh','POST');
  await loadBusiness();
});
