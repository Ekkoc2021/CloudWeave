'use strict';

// The dialog sits over the current workspace so a pending tool input stays in its original page.
// It never submits a decision. Each destination reloads its own authorization-aware review queue.
const operationsDesk=(()=>{
  const inbox='/v1/inbox', messages=inbox+'/messages', policyPath='/admin/inbox/policy';
  const names={TOOL:'工具调用',FLOW:'工作流',MCP:'工具准入',DUTY:'值班交接'};
  const states={PENDING:'待审批',APPROVED:'已通过',USED:'已执行',REJECTED:'已拒绝',EXPIRED:'已过期',
    INVALIDATED:'已失效',CLOSED:'已关闭',REVOKED:'已注销',COMPLETED:'已完成',CANCELLED:'已取消'};
  const kinds={NEW:'新待办',REMINDER:'收到催办',DUE_SOON:'即将到期',ESCALATED:'已升级提醒',TIMEOUT_ESCALATED:'处理超时，请跟进复盘',
    UNASSIGNED:'暂无符合条件的值班人，请联系项目所有者',SLA_BREACH:'准入已超过服务时限，仍需人工审批',
    EXPIRED:'已过期',APPROVED:'审批通过',REJECTED:'审批拒绝',CLOSED:'事项结束',HANDOVER_REQUEST:'有人申请交班',
    HANDOVER_ACCEPTED:'接班已确认',HANDOVER_CANCELLED:'交接结束',DUTY_CHANGED:'值班安排已更新',OFFBOARD:'离职回收'};
  const row=(cls,...nodes)=>{
    const wrap=make('div','',cls);
    wrap.append(...nodes.filter(Boolean));
    return wrap;
  };
  const title=label=>make('h3',label);
  const note=label=>make('p',label,'ops-note');
  const tag=(label,tone='')=>make('span',label,'ops-tag '+tone);
  const meta=(...parts)=>row('ops-meta',...parts);
  const line=(...nodes)=>row('ops-line',...nodes);
  const actions=(...nodes)=>row('ops-actions',...nodes);
  const stack=(...nodes)=>row('ops-stack',...nodes);
  const clock=iso=>iso?dateLabel(iso):'未设置';
  const count=n=>n>99?'99+':String(n);
  const details=(head,desc)=>stack(title(head),note(desc));
  const empty=(head,desc)=>row('ops-empty',glyph('reviews'),details(head,desc));
  const field=(name,caption,settings,values)=>{
    const input=make(values?'select':'input');
    if(values)for(const [id,label] of values)input.add(new Option(label,id));
    Object.assign(input,{name,autocomplete:'off'},settings);
    const label=make('label',caption);
    label.append(input);
    return label;
  };

  const dialog=make('dialog','','ops-dialog');
  dialog.id='opsDesk';
  dialog.setAttribute('aria-labelledby','inboxDialogTitle');
  const heading=make('h2','待办与消息');
  heading.id='inboxDialogTitle';
  const project=make('small');
  const pages=make('div','','ops-pages');
  pages.setAttribute('role','group');
  pages.setAttribute('aria-label','待办与消息分区');
  const body=make('div','','ops-body');
  const alert=make('div','','ops-alert');
  alert.setAttribute('role','alert');
  const status=make('div','','ops-status');
  status.setAttribute('role','status');
  const close=action('关闭',()=>dialog.close());
  const reload=action('刷新列表',()=>{status.textContent='';return load(tab);});
  reload.prepend(glyph('reload'));
  dialog.append(row('ops-head',line(stack(heading,project),actions(reload,close)),pages),alert,status,body);
  document.body.append(dialog);

  let tab='tasks',snapshot,version=0,writing=false,poll,unread=0,unreadOnly=false;
  let cursor=[],focusRef='',search='',typeFilter='',pendingOnly=false,badgeRequest=0;

  function summary(total){
    unread=total;
    const marker=el('opsUnread');
    marker.textContent=count(total);
    marker.hidden=!total;
    el('opsOpen').title=total?'待办与消息 · '+total+' 条未读':'待办与消息';
    const badge=pages.querySelector('[data-ops=messages] b');
    if(badge){badge.hidden=!total;badge.textContent=count(total);}
  }
  async function checkUnread(){
    if(document.hidden||dialog.open||!poll)return;
    const stamp=++badgeRequest;
    try{
      const latest=await api(messages+'?unreadOnly=true&limit=1');
      if(stamp===badgeRequest&&poll)summary(latest.unread);
    }catch(error){
      // A transient delivery failure must not interfere with running or reviewing an Agent.
      if(stamp!==badgeRequest)return;
      if([401,403].includes(error.status))stop();
      el('opsOpen').title='消息暂时不可用，请打开后重试';
    }
  }
  function stop(){
    clearInterval(poll);
    poll=null;
    ++badgeRequest;
    document.removeEventListener('visibilitychange',checkUnread);
    if(dialog.open)dialog.close();
  }
  function enter(){
    stop();
    el('opsOpen').hidden=me.channel==='DELEGATED';
    if(el('opsOpen').hidden)return;
    poll=setInterval(checkUnread,45000);
    document.addEventListener('visibilitychange',checkUnread);
    void checkUnread();
  }
  function report(e){
    alert.textContent=e instanceof TypeError?'连接中断，请刷新列表核对结果后再操作。':e.message;
    alert.scrollIntoView({block:'nearest'});
  }
  function button(label,run,cls=''){
    return action(label,async()=>{
      if(writing)return;
      alert.textContent='';
      status.textContent='';
      try{await run();}
      catch(e){if(dialog.open)report(e);else notify(e.message);}
    },cls);
  }
  function busy(locked){
    writing=locked;
    pages.inert=locked;
    body.inert=locked;
    close.disabled=reload.disabled=locked;
    dialog.setAttribute('aria-busy',String(locked));
  }
  async function commit(path,payload,done,method='POST'){
    if(writing)return;
    busy(true);
    try{
      await api(path,method,payload);
      status.textContent=done;
      await load(tab);
    }finally{busy(false);}
  }
  function drawPages(){
    const allowed={};
    if(me.admin||me.role==='REVIEWER')allowed.tasks='待我审批';
    if(me.role!=='REVIEWER')allowed.mine='我发起的';
    allowed.messages='消息';
    allowed.duty='值班交接';
    if(snapshot.canConfigure)allowed.policy='通知策略';
    if(me.admin)allowed.delivery='投递记录';
    if(!allowed[tab])tab=Object.keys(allowed)[0];
    pages.replaceChildren(...Object.entries(allowed).map(([id,label])=>{
      const b=button(label,async()=>{
        if(tab===id)return;
        cursor=[];focusRef='';search='';typeFilter='';pendingOnly=false;
        await load(id);
      });
      b.dataset.ops=id;
      b.setAttribute('aria-pressed',String(tab===id));
      if(['tasks','messages'].includes(id)){
        const total=id==='messages'?unread:snapshot.items.filter(r=>r.actionable).length;
        const mark=make('b',count(total));
        mark.hidden=!total;
        b.append(mark);
      }
      return b;
    }));
  }

  async function load(next){
    const request=++version;
    tab=next;
    ++badgeRequest;
    alert.textContent='';
    body.replaceChildren(note('正在读取最新权限范围内的事项…'));
    dialog.scrollTop=0;
    try{
      const before=cursor.length?'&before='+encodeURIComponent(cursor.at(-1)):'';
      const query=tab==='messages'?'?limit=20&unreadOnly='+unreadOnly+before:'?unreadOnly=true&limit=1';
      const extra=tab==='delivery'&&me.admin?api(messages+'/deliveries'):
        tab==='policy'&&me.role==='OWNER'?api(policyPath):
        tab==='duty'&&me.role==='OWNER'?api('/admin/inbox/history'):null;
      const [data,notices,detail]=await Promise.all([api(inbox),api(messages+query),extra]);
      if(request!==version||!dialog.open)return;
      snapshot=data;
      summary(notices.unread);
      drawPages();
      body.replaceChildren(tab==='duty'?stack(dutyView(),detail&&historyView(detail)):tab==='policy'?policyView(detail):
        tab==='delivery'?deliveryView(detail):tab==='messages'?messageView(notices):tasks());
    }catch(e){
      if(request!==version||!dialog.open)return;
      body.replaceChildren(empty('暂时无法显示列表','请检查项目访问权限，点击「刷新列表」重试。'));
      report(e);
    }
  }
  async function open(initial,ref=''){
    if(dialog.open||!me||me.channel==='DELEGATED')return;
    cursor=[];focusRef=ref;search='';typeFilter='';pendingOnly=false;unreadOnly=false;
    project.textContent=me.project+' · '+me.user;
    status.textContent='';
    pages.replaceChildren();
    dialog.showModal();
    await load(initial);
  }
  dialog.addEventListener('cancel',e=>{if(writing)e.preventDefault();});
  dialog.addEventListener('close',()=>{
    if(dialog.open)return;
    ++version;
    snapshot=null;
    body.replaceChildren();
    pages.replaceChildren();
    alert.textContent=status.textContent='';
  });
  listen(el('opsOpen'),'click',()=>open(unread?'messages':me.admin||me.role==='REVIEWER'?'tasks':'mine'));
  listen(el('opsQueue'),'click',()=>open('tasks'));
  function jump(item){
    const ref=item.ref.substring(item.ref.indexOf(':')+1);
    if(item.actionable)return button('去审批',async()=>{
      if(running)throw Error('运行结束后才能切换到审批中心。');
      dialog.close();
      await reviewDesk.locate(item.type,ref);
    },'primary');
    if(item.type==='TOOL'&&item.mine&&approvalFlow.hasOriginal(ref))
      return button('回到原申请',async()=>{await approvalFlow.revisit(ref);dialog.close();});
    return null;
  }
  function taskCard(item){
    const card=make('article','','ops-item');
    const state=item.state;
    const late=item.deadline&&Date.parse(item.deadline)<=Date.parse(snapshot.now)&&state==='PENDING';
    const flags=meta(tag(names[item.type]||item.type),
      tag(states[state]||state,state==='PENDING'?'warm':state==='APPROVED'?'good':'neutral'),
      item.escalated&&tag('已升级提醒','danger'),
      late&&tag(item.type==='MCP'?'已超服务时限':'已过截止时间','danger'));
    const when=item.deadline?(item.type==='MCP'?'提醒时限 ':'截止 ')+clock(item.deadline):'未设截止时间';
    const trace=note('发起人 '+item.requester+' · '+clock(item.createdAt)+' 发起 · '+when);
    const footer=actions(jump(item));
    if(item.canRemind)footer.append(button('催办',async()=>{
      if(!confirm('向值班人发送催办提醒？\n'+item.ref+'\n不会延长原审批时限。'))return;
      await commit(inbox+'/remind',{ref:item.ref},'已向值班人发送催办提醒。');
    }));
    const messages=[];
    if(item.reminders)messages.push('已催办 '+item.reminders+' 次');
    if(state==='PENDING'&&item.mine&&!item.canRemind){
      if(!snapshot.duty.enabled)messages.push('本项目尚未启用值班提醒');
      else if(Date.parse(item.nextReminderAt)>Date.parse(snapshot.now))
        messages.push('催办冷却至 '+clock(item.nextReminderAt)+'，请届时刷新列表');
      else messages.push('当前不可继续催办');
    }
    if(item.type==='MCP'&&late)messages.push('仅超时提醒，准入状态由原审批流程决定');
    if(item.mine&&item.type==='TOOL'&&state==='APPROVED')
      messages.push('请在保留原输入的对话页确认执行，审批通过不会自动运行工具');
    card.append(line(stack(flags,title(item.title),trace,make('small',item.ref)),footer));
    if(messages.length)card.append(note(messages.join(' · ')));
    if(item.ref===focusRef)card.classList.add('ops-highlight');
    return card;
  }
  function tasks(){
    const mine=tab==='mine';
    const own=snapshot.items.filter(item=>mine?item.mine:item.actionable);
    const searchBox=make('input');
    Object.assign(searchBox,{type:'search',placeholder:'搜索标题、发起人或申请编号',value:search});
    searchBox.setAttribute('aria-label','搜索审批事项');
    const filters=make('select');
    filters.setAttribute('aria-label','事项类型');
    for(const [type,label] of [['','全部类型'],['TOOL','工具调用'],['FLOW','工作流'],['MCP','工具准入']])
      if(!type||own.some(i=>i.type===type))filters.add(new Option(label,type));
    filters.value=typeFilter;
    if(filters.selectedIndex===-1)filters.value=typeFilter='';
    const toggle=make('input');
    Object.assign(toggle,{type:'checkbox',checked:pendingOnly});
    const only=make('label','','ops-check');
    only.append(toggle,'仅待审');
    const list=make('div','','ops-list');
    const summary=make('small');
    summary.setAttribute('role','status');
    function draw(){
      typeFilter=filters.value;
      search=searchBox.value;
      pendingOnly=toggle.checked;
      const text=search.trim().toLowerCase();
      const rows=own.filter(i=>(!typeFilter||i.type===typeFilter)&&(!mine||!pendingOnly||i.state==='PENDING')&&
        [i.title,i.requester,i.ref].join(' ').toLowerCase().includes(text));
      summary.textContent='显示 '+rows.length+' / '+own.length+' 项';
      if(focusRef)rows.sort((a,b)=>Number(b.ref===focusRef)-Number(a.ref===focusRef));
      if(rows.length)list.replaceChildren(...rows.map(taskCard));
      else list.replaceChildren(own.length?empty('没有匹配的事项','可清除搜索条件，或切换类型。'):
        mine?empty('暂无申请','发起工具调用或审批申请后，可以在此跟进进度。'):
          empty('暂无待你审批的事项','这里只列出你当前有权处理的申请。'));
    }
    searchBox.oninput=filters.onchange=toggle.onchange=draw;
    draw();
    return stack(row('ops-filters',searchBox,filters,mine&&only,summary),
      snapshot.truncated&&note('本次按权限读取至多 500 项，筛选仅作用于已载入的事项。更多记录请到对应审批页查看。'),
      mine?note('催办只发送提醒。保留提交时的页面，工具获批后仍需在原请求中确认执行。'):
        note('点击「去审批」会再次核对项目与对象权限，并打开对应的原审批记录。'),list);
  }

  function messageRow(item){
    const event=make('article','','ops-item ops-message'+(item.readAt?'':' is-new'));
    const prefix=item.ref.split(':')[0];
    const task=snapshot.items.find(t=>t.ref===item.ref);
    const controls=actions();
    if(!item.readAt)controls.append(button('标为已读',async()=>{
      await commit(messages+'/'+item.id+'/read',{},'已标记为已读。');
    }));
    if(prefix==='DUTY')controls.append(button('查看交接',()=>load('duty')));
    else if(task?.actionable||task?.mine)controls.append(button('查看事项',()=>{
      typeFilter='';search='';pendingOnly=false;focusRef=item.ref;
      return load(task.actionable?'tasks':'mine');
    },'primary'));
    event.append(line(stack(meta(tag(names[prefix]||'项目消息'),title(kinds[item.kind]||item.kind),
      !item.readAt&&tag('未读','good')),note(clock(item.createdAt)+' · '+item.ref)),controls));
    return event;
  }
  function messageView(notices){
    const newest=Math.max(0,...notices.items.map(item=>item.id));
    const top=actions(button(unreadOnly?'显示全部':'只看未读',()=>{
      unreadOnly=!unreadOnly;cursor=[];return load('messages');
    }));
    if(!cursor.length&&unread&&newest)top.append(button('全部已读',()=>{
      if(!confirm('将此项目截至列表顶部的所有消息标为已读？审批状态不会改变。'))return;
      return commit(messages+'/read-all',{through:newest},'已标记本次列表及更早的消息。');
    }));
    const bottom=actions();
    if(cursor.length)bottom.append(button('上一页',()=>{cursor.pop();return load('messages');}));
    if(notices.nextCursor)bottom.append(button('下一页',()=>{cursor.push(notices.nextCursor);return load('messages');}));
    return stack(line(title('未读 '+unread+' 条'),top),
      note('已读不代表审批通过。只有当前仍可访问的事项才提供查看入口。'),
      notices.items.length?row('ops-list',...notices.items.map(messageRow)):
        empty(cursor.length?'本页已无消息':unreadOnly?'暂无未读消息':'暂无消息','新的通知会出现在这里。'),bottom);
  }
  function deliveryView(data){
    const failures=data.items.map(item=>{
      const retry=me.role==='OWNER'&&data.enabled&&button('重新投递',async()=>{
        if(!confirm('确认重新投递这条通知？请核对目标通道。\n'+item.ref))return;
        await commit(messages+'/deliveries/'+item.id+'/retry',{attempts:item.attempts},'已重新排队，请稍后刷新投递结果。');
      });
      return row('ops-item',line(stack(title(kinds[item.kind]||item.kind),
        note(item.ref+' · 已尝试 '+item.attempts+' 次 · '+clock(item.failedAt)),note(item.error)),actions(retry)));
    });
    return stack(line(title('外部消息投递'),tag(data.enabled?'已启用':'未启用',data.enabled?'good':'neutral')),
      meta(tag('待投递 '+data.pending),tag('失败待处理 '+data.dead,data.dead?'danger':'neutral')),
      note('显示最近 50 条重试耗尽的失败记录。外部通道由部署者配置，项目所有者可在通道可用后重新投递。站内消息单独保留。'),
      failures.length?row('ops-list',...failures):empty('暂无投递异常','无需手动重试。'));
  }
  const candidates=()=>snapshot.candidates.map(user=>[user.username,user.displayName+' · '+user.username]);
  function person(id){
    const user=snapshot.candidates.find(u=>u.username===id);
    return user?user.displayName+' · '+id:id||'未安排';
  }
  function changeForm(body,submit){
    const form=make('form','','ops-form');
    form.append(body);
    form.addEventListener('submit',async event=>{
      event.preventDefault();
      if(writing)return;
      alert.textContent=status.textContent='';
      try{await submit(Object.fromEntries(new FormData(form)),event.submitter?.value);}
      catch(e){report(e);}
    });
    return form;
  }
  function submitButton(label,value,primary){
    const b=make('button',label,primary?'primary':'');
    b.type='submit';b.value=value;
    return b;
  }
  function dutyView(){
    const d=snapshot.duty;
    if(!d.primary&&!snapshot.canConfigure)return empty('当前未分配值班任务',
      '你仍可在原授权范围内处理事项。值班人员由项目所有者在通知策略中设置。');
    const grid=row('ops-duty',
      row('ops-person',glyph('reviews'),stack(make('small','当班主值'),title(person(d.primary)))),
      row('ops-person',glyph('permissions'),stack(make('small','升级备值'),title(person(d.backup)))));
    const view=stack(line(title('当前值班安排'),tag(d.enabled?'已启用':'未启用',d.enabled?'good':'neutral')),grid,
      note('值班决定通知发给谁。接班人仍须具备相应项目和对象权限，交接不会授予审批权。'));
    if(!d.enabled){
      view.append(note('项目所有者可以在「通知策略」中启用值班提醒并指定主备人员。'));
      return view;
    }
    if(d.pending)view.append(row('ops-pending',title('等待 '+person(d.pending)+' 确认接班'),
      note('接班确认前仍由当前主值接收通知 · 截止 '+clock(d.pendingUntil)),d.pendingReason&&note('交班说明 · '+d.pendingReason)));
    const offer=d.canOffer&&!d.pending;
    const buttons=actions();
    if(offer)buttons.append(submitButton('申请交班','OFFER',true));
    if(d.canAccept)buttons.append(submitButton('拒绝接班','DECLINE'),submitButton('确认接班','ACCEPT',true));
    if(d.canCancel)buttons.append(submitButton('撤回交班','CANCEL'));
    if(!buttons.childElementCount)return view;
    const options=[['','请选择接班人'],...candidates().filter(([id])=>id!==d.primary&&me.user!==id&&me.user!=='u.'+id)];
    const reason=make('textarea');
    Object.assign(reason,{name:'reason',required:true,rows:3,maxLength:200,
      placeholder:'填写交接说明或处理依据，避免包含客户信息和密钥。'});
    const label=make('label','交接说明 · 最多 200 字');label.append(reason);
    view.append(changeForm(stack(offer&&field('target','接班人',{required:true},options),label,buttons),async(data,action)=>{
      const copy={OFFER:'向 '+person(data.target)+' 申请交班',ACCEPT:'确认接班',DECLINE:'拒绝接班',CANCEL:'撤回交班'};
      if(!data.reason.trim())throw Error('请填写交接说明。');
      if(!copy[action]||!confirm(copy[action]+'？'))return;
      const payload={action,version:d.version,reason:data.reason.trim()};
      if(action==='OFFER')payload.target=data.target;
      await commit(inbox+'/handover',payload,'交接状态已更新。');
    }));
    return view;
  }
  function historyView(records){
    const history=make('details','','ops-history');
    history.append(make('summary','值班变更记录 · 最近 '+records.length+' 条'));
    const labels={CONFIGURE:'调整策略',OFFER:'申请交班',ACCEPT:'确认接班',CANCEL:'撤回交班',DECLINE:'拒绝接班',
      TIMEOUT:'交接过期',OFFBOARD:'离职移交'};
    for(const r of records)history.append(row('ops-log',
      meta(tag(labels[r.action]||r.action),make('b',r.actor),make('small',clock(r.createdAt))),
      note('主值 '+person(r.primary)+' · 备值 '+person(r.backup)),note(r.reason)));
    return history;
  }
  function policyView(policy){
    const options=[['','未安排'],...candidates()];
    const toggle=make('input');
    Object.assign(toggle,{type:'checkbox',name:'enabled',checked:policy.enabled});
    const enabled=make('label','','ops-check');
    enabled.append(toggle,'启用值班提醒');
    const params=[
      ['cooldownSeconds','催办间隔（秒）',5,3600],
      ['maxReminders','每项最多催办（次）',1,10],
      ['warnSeconds','提前提醒（秒）',1,86400],
      ['escalateSeconds','提前升级（秒）',1,86400],
      ['handoverMinutes','接班确认时限（分钟）',1,1440],
      ['mcpSlaMinutes','准入服务时限（分钟）',1,10080]
    ];
    const form=changeForm(stack(line(title('值班与催办策略'),enabled),
      note('主备人员须为已获得审批权限的不同平台成员，交接期间请先完成交接或撤回再修改。'),
      note('按当前项目生效。提前提醒和提前升级均从截止时间向前计算。工具准入超时只发送提醒，不能自动同意或拒绝。'),
      row('ops-grid',field('primary','主值人员',{value:policy.primary||''},options),
        field('backup','备值人员',{value:policy.backup||''},options),
        ...params.map(([name,caption,min,max])=>field(name,caption,{type:'number',value:policy[name],min,max,step:1,required:true}))),
      actions(submitButton('保存通知策略','save',true))),async data=>{
        const body={version:policy.version,enabled:!!data.enabled,primary:data.primary||null,backup:data.backup||null};
        for(const [name] of params)body[name]=Number(data[name]);
        if(body.enabled&&(!body.primary||!body.backup))throw Error('启用时请同时选择主值和备值人员。');
        if(body.primary&&body.primary===body.backup)throw Error('主值与备值必须由不同成员担任。');
        if(body.warnSeconds<=body.escalateSeconds)throw Error('提前提醒的秒数必须大于提前升级的秒数。');
        if(!confirm('确认更新 '+me.project+' 的通知策略？'))return;
        await commit(policyPath,body,'项目通知策略已保存。','PUT');
      });
    return form;
  }
  return {enter,stop,open};
})();
