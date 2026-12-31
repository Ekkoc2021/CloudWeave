'use strict';

// These switches govern the application, including the current online version.
// Draft publication and changing a live permission are separate server operations.
const toolRules=(()=>{
  const modes={AUTO:'自动调用',SINGLE:'单人审批',DUAL:'双人复核',DENY:'禁止调用'};
  let params={}, rules, initial, live, bound, active;
  const read=()=>({
    ttlSeconds:Math.round(Number(value('callTtl'))*60),
    rules:Array.from(rules,([tool,mode])=>({tool,mode})).filter(r=>r.mode!=='AUTO')
  });
  function init(fields,policy,draft,copy=false){
    params=fields;
    rules=new Map((policy?.rules||[]).map(r=>[r.tool,r.mode]));
    active=copy?0:(policy?.revision||0);
    bound=draft&&!copy?value('key'):'';
    live=!copy&&!!draft?.activeId;
    el('callTtl').value=(policy?.ttlSeconds??900)/60;
    el('callTtl').readOnly=me.role!=='OWNER';
    // A new key has no policy. Include copied restrictions in the first atomic save.
    initial=copy?JSON.stringify({ttlSeconds:900,rules:[]}):JSON.stringify(read());
    draw();
  }
  function indicator(){
    const version=active?'策略 v'+active:'默认自动';
    text('policyVersion',JSON.stringify(read())!==initial?'策略待保存':version);
  }
  el('callTtl').addEventListener('input',()=>{if(rules)indicator();});
  function draw(){
    if(!rules)return;
    const selected=[...el('tools').querySelectorAll('.toolEnabled:checked')].map(i=>i.value);
    const names=new Set([...selected.filter(t=>Object.hasOwn(params,t)),...rules.keys()]);
    const node=el('ruleList');
    node.replaceChildren();
    el('callPolicy').hidden=!names.size||el('bindings').hidden;
    el('callTtl').disabled=el('callPolicy').hidden;
    indicator();
    text('policyNote',me.role==='OWNER'?
      '与草稿一起保存。撤下工具后保留原策略，改为自动可移除限制。实际期限还受项目审批窗口限制。':
      '只有项目所有者可调整策略，保存草稿不会更改调用限制。');
    for(const name of names){
      const row=make('label','','ruleLine'), control=make('select');
      const enabled=selected.includes(name);
      const caption=make('span',name);
      caption.append(make('small',enabled?'对象参数 · '+(params[name]||'检查绑定'):'不在当前选择内'));
      for(const [key,label] of Object.entries(modes))control.add(new Option(label,key));
      control.value=rules.get(name)||'AUTO';
      control.disabled=me.role!=='OWNER';
      control.setAttribute('aria-label',name+' 调用策略');
      control.onchange=()=>{rules.set(name,control.value);indicator();};
      row.append(caption,control);node.append(row);
    }
  }
  function pick(name,enabled){
    const field=params[name];
    if(enabled&&Object.hasOwn(params,name)&&field){
      const names=new Set(value('inputNames').split(/[,，\s]+/).filter(Boolean));
      if(!names.has(field)){
        names.add(field);el('inputNames').value=[...names].join(',');
        el('inputNames').dispatchEvent(new Event('input',{bubbles:true}));
        el('debugParams').open=true;
        el('testInputs').placeholder=JSON.stringify({[field]:'WO-21'});
      }
    }
    draw();
  }
  function prepare(){
    if(JSON.stringify(read())===initial)return null;
    const payload=read();
    if(!(payload.ttlSeconds>=60&&payload.ttlSeconds<=86400))throw Error('审批有效期为 1 至 1440 分钟');
    if(live&&!confirm('调用策略会立即影响线上版本，旧审批将失效。仍要保存吗？'))throw Error('未保存，更改仍在编辑器中。');
    return {...payload,expectedRevision:active};
  }
  async function save(id,change,policy){
    const path='/admin/agents/'+id;
    if(!policy)return api(path,'PUT',change);
    if(bound&&bound!==id)throw Error('应用已切换，请重新核对调用策略。');
    const saved=await api(path+'/configured-draft','PUT',{...change,policy});
    if(value('key')===id){
      active=saved.policy.revision;bound=id;initial=JSON.stringify(read());draw();
    }
    return saved.draft;
  }
  return {init,pick,draw,prepare,save};
})();

const approvalFlow=(()=>{
  const labels={PENDING:'等待复核',APPROVED:'已通过',REJECTED:'已拒绝',EXPIRED:'已过期',USED:'已使用',INVALIDATED:'已失效'};
  const pending=new Map();
  function claims(ticket){
    return ticket.tools.map(t=>t.tool+' / '+t.object).join('、');
  }
  function card(ticket,canDecide,reload){
    const item=make('article','','panel approvalItem');
    const head=make('div','','row');
    head.append(make('h3',ticket.agentKey),make('span',labels[ticket.status]||ticket.status,'approvalState'));
    item.append(head,make('p',claims(ticket),'claimText'),
      make('small','申请人 '+ticket.requester+' · '+ticket.approved+' / '+ticket.required+' 人已通过 · '+dateLabel(ticket.expiresAt)+' 截止'),
      make('small','版本 '+ticket.releaseId+' · 申请 '+ticket.id));
    for(const d of ticket.decisions||[]){
      item.append(make('p',d.reviewer+' · '+(d.action==='APPROVE'?'同意':'拒绝')+' · '+dateLabel(d.createdAt)+'　'+d.reason));
    }
    if(canDecide){
      const reason=make('textarea');
      reason.rows=2;reason.maxLength=300;reason.placeholder='核对操作对象及业务依据后填写审批意见';
      reason.setAttribute('aria-label','审批意见');
      const controls=make('div','','row');
      async function decide(actionName){
        if(!reason.value.trim()){reason.focus();throw Error('请填写审批意见');}
        if(!confirm((actionName==='APPROVE'?'同意':'拒绝')+'本次调用申请？\n'+claims(ticket)))return;
        item.inert=true;
        try{
          const result=await api('/admin/tool-approvals/'+ticket.id+'/decisions','POST',
            {action:actionName,expectedVersion:ticket.version,reason:reason.value.trim()});
          notify(labels[result.status]||'审批已记录');await reload();
        }finally{item.inert=false;}
      }
      controls.append(action('拒绝',()=>decide('REJECT')),action('同意调用',()=>decide('APPROVE'),'primary'));
      item.append(reason,controls);
    }
    return item;
  }
  // No tokens, messages or object identifiers are persisted to browser storage.
  function render(id,entry){
    const node=el(id),ticket=entry.ticket;
    node.hidden=false;
    node.replaceChildren(make('strong',labels[ticket.status]+' · '+ticket.approved+'/'+ticket.required),
      make('p',claims(ticket)),make('small','申请 '+ticket.id,'claimText'),
      make('small','版本 '+ticket.releaseId,'claimText'),
      make('small','截止 '+dateLabel(ticket.expiresAt)+' · 原输入和授权仅在本页有效'));
    if(ticket.status==='PENDING'){
      node.append(make('small','工具尚未执行。保留本页和输入，请另一位审批人在独立会话的「审批中心 → 调用待审」核对申请号与对象。'));
      node.append(action('刷新审批状态',async()=>{
        const fresh=await api('/v1/tool-approvals/'+ticket.id);
        if(pending.get(id)!==entry)return;
        entry.ticket=fresh;render(id,entry);
      }));
      if(me.channel!=='DELEGATED')
        node.append(action('查看进度与催办',()=>operationsDesk.open('mine','TOOL:'+ticket.id)));
    }else if(ticket.status==='APPROVED'){
      node.append(make('small','只授权本次输入，确认执行后才会开始运行。'));
      node.append(action('执行已批准的请求',()=>{
        if(id==='chatApproval')el('compose').requestSubmit(el('send'));
        else el('studioRun').click();
      },'primary'));
    }else{
      pending.delete(id);
      node.append(make('p','该申请已结束。再次提交会使用新的请求标识。'));
    }
  }
  function clear(id){pending.delete(id);el(id).hidden=true;el(id).replaceChildren();}
  async function start(id,key,body){
    const path='/v1/agents/'+key;
    const signature=JSON.stringify([path,body]);
    let entry=pending.get(id);
    if(entry&&entry.signature!==signature){
      if(!confirm('请求内容已变化。原申请不会授权新输入，是否另行发起？'))return null;
      clear(id);entry=null;
    }
    if(!entry){
      entry={signature,headers:{'Idempotency-Key':crypto.randomUUID()}};
      pending.set(id,entry);
    }
    if(entry.ticket?.status==='PENDING'){
      entry.ticket=await api('/v1/tool-approvals/'+entry.ticket.id);
      if(pending.get(id)===entry)render(id,entry);
      return null;
    }
    try{
      const run=await api(path+'/runs','POST',body,entry.headers);
      if(pending.get(id)===entry)clear(id);
      if(entry.ticket?.status==='APPROVED'){
        return {...run,approval:{id:entry.ticket.id,approved:entry.ticket.approved}};
      }
      return run;
    }catch(err){
      if(err.code!=='TOOL_APPROVAL_REQUIRED'){
        if(err.status>=400&&err.status<500&&pending.get(id)===entry)clear(id);
        throw err;
      }
      if(!entry.ticket&&!confirm('这次运行涉及受控工具。向独立审批人提交工具和操作对象，批准后由你确认执行。是否提交？')){
        clear(id);return null;
      }
      entry.ticket=await api(path+'/tool-approvals','POST',body,entry.headers);
      if(pending.get(id)===entry)render(id,entry);
      return null;
    }
  }
  function original(ticketId){
    return Array.from(pending).find(([,entry])=>entry.ticket?.id===ticketId);
  }
  async function revisit(ticketId){
    const found=original(ticketId);
    if(!found||running)throw Error('当前页面未保留原请求或仍在运行，请回原窗口操作。');
    const [id,entry]=found;
    const fresh=await api('/v1/tool-approvals/'+ticketId);
    if(pending.get(id)!==entry||running)throw Error('原始请求已变化。');
    ++navigation;
    show(id==='chatApproval'?'chat':'edit');
    entry.ticket=fresh;
    render(id,entry);
    el(id).scrollIntoView({block:'center'});
  }
  return {start,clear,card,hasOriginal:id=>!!original(id),revisit};
})();

const releaseChecks=(()=>{
  function setup(id,draft){
    const node=el(id);node.replaceChildren();
    node.hidden=!draft?.requiresEvaluation&&!draft?.requiresCanary;
    if(node.hidden)return;
    if(draft.requiresCanary)node.append(make('p','首次发布后，后续版本需前往生产治理发起灰度。'));
    if(!draft.requiresEvaluation)return;
    node.append(make('h3','评测准入证据'),make('small','填写独立评测的标识，切换流量时会再次核验。'));
    const grid=make('div','','grid');
    for(const [key,title] of Object.entries({plan:'复测计划',baseline:'基线批次',candidate:'候选批次',suite:'题集',release:'影子发布版本'})){
      const input=make('input'),label=make('label',title);
      input.dataset.evidence=key;input.placeholder='UUID';input.autocomplete='off';
      label.append(input);grid.append(label);
    }
    node.append(grid);
  }
  function evidence(id){
    const inputs=el(id).querySelectorAll('[data-evidence]');
    if(!inputs.length)return undefined;
    const obj={};
    for(const i of inputs){
      if(!/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(i.value.trim())){
        i.focus();throw Error('请核对评测准入标识');
      }
      obj[i.dataset.evidence]=i.value.trim();
    }
    return obj;
  }
  return {setup,evidence};
})();
