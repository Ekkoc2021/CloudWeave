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
const dispatchStates = {
  MANUAL:'待人工核对', READY:'排队中', SENDING:'派发中', VERIFY:'查证派单', APPLIED:'已派单',
  UNDO_READY:'等待补偿', UNDOING:'补偿中', VERIFY_UNDO:'查证补偿', COMPENSATED:'已撤销', BLOCKED:'已拦截'
};
let dispatchVisit = 0;

function dispatchWait(seconds){
  if(seconds < 60)return '不足 1 分钟';
  if(seconds < 3600)return Math.floor(seconds / 60)+' 分钟';
  if(seconds < 86400)return Math.floor(seconds / 3600)+' 小时 '+Math.floor(seconds % 3600 / 60)+' 分钟';
  return Math.floor(seconds / 86400)+' 天 '+Math.floor(seconds % 86400 / 3600)+' 小时';
}

function dispatchToolbar(page, state){
  const toolbar = make('div','','row');
  const pending = make('div');
  pending.setAttribute('role','status');
  pending.append(make('strong','项目待人工核对 '+page.manualCount+' 条'));
  if(page.manualCount){
    pending.append(make('small','　最久等待 '+dispatchWait(page.oldestManualSeconds)+
      (page.ageEstimated ? '（含按审批时间估算的历史记录）' : '')));
  }
  const actions = make('div','','actions');
  if(state !== 'MANUAL' && page.manualCount){
    actions.append(action('查看待办',()=>loadDispatches('MANUAL'),'primary'));
  }
  const label = make('label','派单状态');
  const filter = make('select');
  filter.id = 'dispatchState';
  filter.add(new Option('全部状态',''));
  for(const [key,title] of Object.entries(dispatchStates))filter.add(new Option(title,key));
  filter.value = state;
  listen(filter,'change',()=>loadDispatches(filter.value));
  label.append(filter);
  actions.append(label,action('刷新台账',()=>loadDispatches(state)));
  toolbar.append(pending,actions);
  return toolbar;
}

function dispatchDecision(item, state, row, actions){
  const undo = item.state === 'APPLIED';
  const label = undo ? '申请撤销派单' : '再次查证';
  const form = make('form','','stack');
  form.hidden = true;
  const input = make('textarea');
  input.required = true;
  input.maxLength = 300;
  input.rows = 2;
  const field = make('label',item.ticket+' · '+label+'原因');
  field.append(input);
  const controls = make('div','','actions');
  const open = action(label,()=>{
    form.hidden = false;
    input.focus();
  });
  const cancel = action('取消',()=>{
    input.value = '';
    form.hidden = true;
    open.focus();
  });
  const submit = make('button',undo ? '确认申请撤销' : '确认查证','primary');
  submit.type = 'submit';
  controls.append(cancel,submit);
  form.append(field,make('small',undo ? '提交后由后台请求下游撤销。请核对工单号和版本。' :
    '仅查询下游回执，不会重发派单或撤销请求。'),controls);
  listen(form,'submit',async()=>{
    const reason = input.value.trim();
    if(!reason)throw Error('请填写操作原因');
    cancel.disabled = true;
    try{
      await api('/admin/dispatches/'+item.id+(undo?'/compensate':'/verify'),'POST',{reason,version:item.version});
      notify(label+'请求已入队，请刷新台账核对回执');
      if(row.isConnected)await loadDispatches(state);
    } finally {
      cancel.disabled = false;
    }
  });
  actions.append(open);
  row.append(form);
}

function dispatchRow(item,state){
  const row = make('article','','stack panel');
  const heading = make('div','','row');
  const actions = make('div','','actions');
  const history = make('div','','stack');
  history.hidden = true;
  const showHistory = action('操作记录',async()=>{
    if(!history.hidden){
      history.hidden = true;
      showHistory.textContent = '操作记录';
      showHistory.setAttribute('aria-expanded','false');
      return;
    }
    const decisions = await api('/admin/dispatches/'+item.id+'/decisions');
    history.replaceChildren(...decisions.map(d=>make('small',dateLabel(d.created_at)+' · '+d.actor+' · '+
      (d.operation==='COMPENSATE'?'申请撤销':'查证')+' · '+d.reason)));
    if(!decisions.length)history.append(make('small','还没有补偿或复核记录'));
    history.hidden = false;
    showHistory.textContent = '收起记录';
    showHistory.setAttribute('aria-expanded','true');
  });
  showHistory.setAttribute('aria-expanded','false');
  actions.append(showHistory);
  heading.append(make('h3',item.ticket+' · v'+item.expected+' · '+dispatchStates[item.state]),actions);
  row.append(heading,make('small',dateLabel(item.approvals_at)+' · 审批人 '+item.reviewer+
    ' · 动作 '+item.id+' · '+(item.detail||'等待回执')));
  if(item.reason)row.append(make('small','撤销申请 '+item.undo_by+' · '+item.reason));
  row.append(history);
  if(['APPLIED','MANUAL'].includes(item.state))dispatchDecision(item,state,row,actions);
  return row;
}

function dispatchPager(page,state,trail){
  const bar = make('div','','row');
  const buttons = make('div','','actions');
  const previous = action('上一页',()=>loadDispatches(state,trail.slice(0,-1),true));
  const next = action('下一页',()=>loadDispatches(state,[...trail,page.nextCursor],true));
  previous.disabled = !trail.length;
  next.disabled = !page.nextCursor;
  buttons.append(previous,next);
  bar.append(make('small','第 '+(trail.length+1)+' 页 · 本页 '+page.items.length+' 条 · 按审批时间倒序'),buttons);
  return bar;
}

async function loadDispatches(state='',trail=[],scroll=false){
  const visit = ++dispatchVisit;
  const list = el('dispatchList');
  list.replaceChildren();
  el('dispatchPanel').hidden = me.role !== 'OWNER';
  if(me.role !== 'OWNER')return;
  list.append(make('small','正在读取台账…'));
  const query = new URLSearchParams({limit:'25'});
  if(state)query.set('state',state);
  if(trail.length)query.set('cursor',trail.at(-1));
  try {
    const page = await api('/admin/dispatches/page?'+query);
    if(visit !== dispatchVisit)return;
    list.replaceChildren(dispatchToolbar(page,state),dispatchPager(page,state,trail));
    for(const item of page.items)list.append(dispatchRow(item,state));
    if(!page.items.length)list.append(make('small',state?'当前筛选没有派单记录。':'还没有通过审批的派单。'));
    if(page.items.length > 5)list.append(dispatchPager(page,state,trail));
    if(scroll){
      list.scrollIntoView({block:'start'});
      el('dispatchState').focus({preventScroll:true});
    }
  } catch(error) {
    if(visit !== dispatchVisit)return;
    list.replaceChildren(make('small','台账未加载 · '+error.message),action('从第一页重试',()=>loadDispatches(state)));
  }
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
