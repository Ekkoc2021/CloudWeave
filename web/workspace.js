'use strict';

// Icons are local paths. Labels, application names and review material always use textContent.
const glyph = (() => {
  const paths = {
    home:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
    edit:'M5 4h8M5 12h3m6 0h5M5 20h9m5 0h1M19 4h1M13 4a3 3 0 1 0 6 0 3 3 0 0 0-6 0M8 12a3 3 0 1 0 6 0 3 3 0 0 0-6 0M14 20a2.5 2.5 0 1 0 5 0 2.5 2.5 0 0 0-5 0',
    flows:'M3 3h7v6H3zM14 15h7v6h-7zM6.5 9v5q0 4 4 4H14M10 6h4q4 0 4 4v1',
    business:'M3 8h18v12H3zM8 8V5q0-1 1-1h6q1 0 1 1v3M3 12q9 5 18 0M12 13v3',
    quality:'M12 3 3 7v5c0 4 4 7 9 9 5-2 9-5 9-9V7zM8 12l3 3 5-6',
    evaluations:'M4 3v17h17M8 15v-4m5 4V6m5 9V9',
    models:'M12 2 3 7v10l9 5 9-5V7zM3 7l9 5 9-5m-9 5v10M7.5 4.5l9 5',
    kb:'M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14',
    capabilities:'M9 3v5m6-5v5M5 8h14m-2 0v4a5 5 0 0 1-10 0V8m5 9v4',
    memories:'M3 6c0-5 18-5 18 0s-18 5-18 0v12c0 5 18 5 18 0V6M3 12c0 5 18 5 18 0',
    reviews:'M9 4H6q-2 0-2 2v14q0 1 2 1h12q2 0 2-2V6q0-2-2-2h-3M9 2h6v4H9zM8 13l3 3 5-6',
    permissions:'M12 2 3.5 5v6q0 7 8.5 11 8.5-4 8.5-11V5zM9 12l2 2 4-5',
    governance:'M2 12h5l3-9 4 18 3-9h5',
    policies:'M3 11a9 9 0 0 1 16-5l2 2m0-5v5h-5m5 5a9 9 0 0 1-16 5l-2-2m0 5v-5h5',
    production:'M2 8l10-5 10 5-10 5zM2 12l10 5 10-5M2 16l10 5 10-5',
    logout:'M10 4H4v16h6M9 12h12m-4-4 4 4-4 4',menu:'M3 5h18M3 12h18M3 19h18',
    plus:'M5 12h14M12 5v14',arrow:'M4 12h16m-6-6 6 6-6 6',back:'M20 12H4m6-6-6 6 6 6',
    search:'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0m-2 5 6 6',
    bot:'M5 7h14q2 0 2 3v7q0 3-3 3H6q-3 0-3-3v-7q0-3 2-3M12 7V3m-1 0h2M8 12v2m8-2v2M1 12v3m22-3v3',
    spark:'M10 4q1 8 8 9-7 1-8 9-1-8-8-9 7-1 8-9M19 2v6m-3-3h6',
    publish:'M21 3 3 10l8 3 3 8zM11 13 21 3',
    chat:'M21 11a9 8 0 1 0-16 5l-1 5 6-2a9 8 0 0 0 11-8ZM8 11h.1M12 11h.1M16 11h.1',
    tool:'M3 4h7v7H3zM14 14h7v7h-7zM3 15h7v6H3zM17.5 3v7M14 6.5h7',
    code:'m8 6-6 6 6 6m8-12 6 6-6 6M14 3l-4 18'
  };
  Object.assign(paths,{box:paths.models,check:paths.reviews,reload:paths.policies,layers:paths.production});
  return name=>{
    const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
    svg.setAttribute('viewBox','0 0 24 24');svg.setAttribute('aria-hidden','true');svg.classList.add('glyph');
    const path=document.createElementNS(svg.namespaceURI,'path');
    path.setAttribute('d',paths[name]);svg.append(path);
    return svg;
  };
})();

const agentStarters = {
  CHAT:{title:'通用对话', icon:'chat', line:'多轮问答与内容创作', name:'客服咨询助手',
    prompt:'你是客服咨询助手。先确认用户的需求，再用简短的步骤回答。缺少事实依据时请明确说明，不编造业务进度或处理承诺。',
    sample:'家里的宽带连不上，应该先检查什么？'},
  RAG:{title:'知识问答',icon:'kb',line:'基于知识库回答并引用来源', name:'业务知识助手',
    prompt:'你是业务知识助手。只根据检索材料作答，引用相应出处。材料不足时，说明缺少的信息并引导用户补充。',
    sample:'办理新业务需要准备哪些材料？'},
  AGENT:{title:'工具助手',icon:'capabilities',line:'调用授权工具，可指定每轮必调项',name:'日程助手',
    prompt:'你是日程助手。使用日期工具确定今天的日期，再根据用户给出的时间和任务制定日程。不要声称已经创建或修改了日历。',
    sample:'今天是几号？帮我安排接下来三天的学习计划。'},
  COMPOSED:{title:'自由组合',icon:'layers',line:'组合记忆、知识库与工具',name:'综合服务助手',
    prompt:'你是综合服务助手。结合对话上下文理解问题，按需要参考已绑定的知识和工具。区分已核实的结果与建议，信息不完整时先追问。',
    sample:'帮我梳理一下办理业务前应确认的信息。'}
};

// Layered elliptical threads form the workspace mark, rendered once locally at display resolution.
function paintWeave(canvas){
  const ctx=canvas.getContext('2d');
  if(!ctx)return;
  canvas.width=1080;canvas.height=660;ctx.scale(2,2);
  ctx.translate(313,160);ctx.rotate(-.29);
  const tau=2*Math.PI;
  for(let i=0;i<3;i++){
    ctx.beginPath();ctx.ellipse(0,0,210+i*35,88+i*20,.02,0,tau);
    ctx.strokeStyle='rgba(112,112,235,.19)';ctx.lineWidth=.8;ctx.stroke();
  }
  const slices=[];
  for(let i=0;i<460;i++){
    const a=i*tau/460;
    const r=104+17*Math.cos(3*a);
    const x=r*Math.cos(a)*1.18,y=r*Math.sin(a)*.8;
    const z=Math.sin(3*a+.5);
    const twist=1.5*a+.7;
    const u=Math.cos(twist)*52,v=Math.sin(twist)*42;
    slices.push({x,y,z,u,v,a});
  }
  // A folded band with a continuous cyan-to-violet edge.
  for(const s of slices.slice().sort((a,b)=>a.z-b.z)){
    const p=Math.cos(s.a),q=Math.sin(s.a);
    const dx=s.u*p,dy=s.u*q*.78+s.v,cy=s.y+21*s.z;
    const grad=ctx.createLinearGradient(s.x-dx,cy-dy,s.x+dx,cy+dy);
    const hue=235+24*Math.sin(s.a*2+.3);
    const l=8*s.z;
    grad.addColorStop(0,'hsl('+(hue-24)+' 96% '+(77+l)+'%)');
    grad.addColorStop(.34,'hsl('+hue+' 90% '+(61+l)+'%)');
    grad.addColorStop(.73,'hsl('+(hue+7)+' 87% '+(67+l)+'%)');
    grad.addColorStop(1,'hsl('+(hue+13)+' 100% '+(84+l)+'%)');
    ctx.beginPath();ctx.moveTo(s.x-dx,cy-dy);ctx.lineTo(s.x+dx,cy+dy);
    ctx.lineWidth=3.4;ctx.strokeStyle=grad;ctx.stroke();
    ctx.lineWidth=.65;ctx.strokeStyle='rgba(255,255,255,.34)';ctx.stroke();
  }
  for(const [x,y,r] of [[-208,-19,5],[182,48,6],[125,-96,3],[-156,78,3]]){
    ctx.beginPath();ctx.arc(x,y,r,0,tau);ctx.fillStyle='#998afe';ctx.fill();
  }
}
const workbench=(()=>{
  const nav=el('nav'), settings=el('settings');
  let drafts=[], filter='all', dirty=false, editing=false;
  for(const button of nav.querySelectorAll('button')) button.dataset.icon=button.dataset.go;
  for(const item of document.querySelectorAll('[data-icon]'))item.prepend(glyph(item.dataset.icon));
  const mobile=matchMedia('(max-width: 900px)');
  function menu(open){
    document.body.classList.toggle('navOpen',open);
    el('shade').hidden=!open;
    el('toggleNav').setAttribute('aria-expanded',String(open));
    if(!el('topline').hidden)el('shell').inert=mobile.matches&&!open;
  }
  el('toggleNav').onclick=()=>menu(!document.body.classList.contains('navOpen'));
  el('shade').onclick=()=>menu(false);
  mobile.addEventListener('change',()=>menu(false));
  document.addEventListener('keydown',e=>{if(e.key==='Escape')menu(false);});
  function enter(){
    document.body.classList.add('signedIn');
    el('topline').hidden=false;
    el('project').append(document.createTextNode(me.project));
    text('who',me.user);
    text('avatar',me.user.slice(0,1).toUpperCase());
    text('spaceRole',({OWNER:'项目所有者',ADMIN:'管理员',DEVELOPER:'开发者',REVIEWER:'工具审批人'})[me.role]||'项目成员');
    if(me.admin)paintWeave(el('weaveArt'));
    menu(false);
  }
  function show(id){
    const button=Array.from(nav.querySelectorAll('[data-go]')).find(b=>b.dataset.go===id);
    text('crumb',button?.textContent||el(id).querySelector('h1')?.textContent||'工作空间');
    menu(false);
  }
  function templateButton(mode,inline){
    const item=agentStarters[mode];
    const button=action('',()=>inline?applyTemplate(mode):create(mode,''),'starter');
    button.dataset.mode=mode;
    const mark=make('span','','modeMark');mark.append(glyph(item.icon));
    const copy=make('span');copy.append(make('strong',item.title));
    if(!inline)copy.append(make('small',item.line));
    button.append(mark,copy,glyph('arrow'));
    return button;
  }
  for(const mode of Object.keys(agentStarters)){
    el('starterCards').append(templateButton(mode,false));
    el('editorTemplates').append(templateButton(mode,true));
  }
  function create(mode,prompt){
    if(running)throw Error('请等待当前运行结束');
    return edit(undefined,{mode,prompt});
  }
  listen(el('quickExpert'),'click',()=>create(value('quickMode'),value('quickPrompt')));
  listen(el('quickForm'),'submit',()=>guided.open({mode:value('quickMode'),prompt:value('quickPrompt')}));
  listen(el('guideDemo'),'click',()=>guided.open({demo:true}));
  el('quickPrompt').onkeydown=e=>{
    if(e.key==='Enter'&&(e.ctrlKey||e.metaKey)&&!e.isComposing)el('quickForm').requestSubmit();
  };
  function template(mode,custom){
    const item=agentStarters[mode];
    const suggestTool=mode==='AGENT'&&!custom && el('tools').querySelector('.toolEnabled[value="current_date"]');
    el('mode').value=mode;
    const title=custom?.split(/[，。！？\n]/)[0].replace(/^你是(一名|一个)?/,'').trim();
    el('name').value=title?title.slice(0,32):(mode==='AGENT'&&!suggestTool?item.title:item.name);
    if(mode==='RAG'&&indexes.length===1)el('knowledgeBase').value=indexes[0].kb;
    el('key').value='agent-'+crypto.randomUUID().slice(0,8);
    el('instructions').value=custom||(mode==='AGENT'&&!suggestTool?
      '只在授权范围内调用工具。返回结果不足时请说明缺少的信息，不要编造工具数据。':item.prompt);
    el('testMessage').value=custom||mode==='AGENT'&&!suggestTool?'请介绍你可以提供的帮助。':item.sample;
    if(suggestTool)suggestTool.checked=true;
    el('mode').dispatchEvent(new Event('change',{bubbles:true}));
    el('editorTemplates').hidden=true;
    dirty=true;
  }
  function applyTemplate(mode){
    return create(mode,'');
  }
  function prepare(draft,starter){
    editing=true;dirty=false;
    onboarding.editor();
    el('qualityFromDraft').hidden=!draft||!el('key').readOnly;
    el('editorTemplates').hidden=true;
    el('starterPick').hidden=!!draft;
    el('debugParams').open=!!draft?.spec.inputNames?.length;
    el('debugHistory').open=false;
    for(const fold of folds)fold.open=!!draft&&!!fold.querySelector('#studioSkills,#studioContracts,#inputNames');
    syncFolds();
    if(starter)template(starter.mode,starter.prompt);
    if(!draft)el('quickPrompt').value='';
    updateMode();
    el('drafts').parentNode.hidden=!el('drafts').children.length&&!el('history').children.length;
  }
  el('starterPick').onclick=()=>{el('editorTemplates').hidden=!el('editorTemplates').hidden;};
  function updateMode(){
    el('toolTip').hidden=el('bindings').hidden;
    el('instructions').closest('label').dataset.count=el('instructions').value.length+' / 8000';
  }
  function markDirty(e){
    if(!e.target.closest('#studioDebug')&&!['feedbackRun','feedbackReason'].includes(e.target.id)){
      dirty=true;
      if(el('studioStatus').textContent.startsWith('预检通过'))text('studioStatus','配置已更改，请重新预检');
    }
    updateMode();
  }
  el('mode').addEventListener('change',toolRules.draw);
  settings.addEventListener('input',markDirty);
  settings.addEventListener('change',markDirty);
  const folds=[...settings.querySelectorAll('.sectionFold')];
  function syncFolds(){text('expandAll',folds.every(f=>f.open)?'全部收起':'全部展开');}
  for(const fold of folds)fold.ontoggle=syncFolds;
  el('expandAll').onclick=()=>{
    const next=folds.some(f=>!f.open);
    for(const fold of folds)fold.open=next;
    syncFolds();
  };
  function locate(id){
    const target=el(id);
    reveal(target);
    target.scrollIntoView({block:'center'});
  }
  function reveal(target){
    if(target.closest('.sectionFold'))onboarding.expert();
    for(let fold=target.closest('details');fold;fold=fold.parentElement?.closest('details'))fold.open=true;
  }
  settings.addEventListener('invalid',e=>reveal(e.target),true);
  function lock(){
    el('edit').inert=true;
    return ()=>{el('edit').inert=false;};
  }
  function canReplace(){
    return !dirty || confirm('当前配置尚未保存，确定放弃并切换吗？');
  }
  function saved(){dirty=false;editing=false;}
  function home(rows){
    onboarding.home();
    drafts=rows;filter='all';el('search').value='';
  }
  async function accessExample(app){
    const path='/v1/agents/'+app.agentKey,visit=navigation;
    const contract=await api(path+'/contract');
    if(visit!==navigation)return;
    const body=JSON.stringify({message:'请处理本次请求',inputs:Object.fromEntries(app.inputNames.map(k=>[k,'替换为已授权的值']))},null,2);
    el('qualityFromContract').hidden=!me.admin;
    el('qualityFromContract').dataset.key=app.agentKey;
    text('integrationTitle',app.name+' · 接口接入');
    text('integrationVersion','当前发布 '+contract.releaseId);
    const mode=contract.apiOutput.mode;
    text('integrationExample',[
      'POST '+location.origin+path+'/invoke'+(mode==='AUTO'?'?stream=true':''),
      'Authorization: Bearer <业务成员令牌>',
      'Idempotency-Key: <每次业务请求生成唯一标识>',
      'Content-Type: application/json','',body,
      '',...(mode==='AUTO'?['整包 JSON　POST '+path+'/invoke?stream=false']:[]),
      ...(mode!=='JSON'?['SSE　reasoning.delta / step.started / tool.returned / answer.delta',
        '结束事件　run.completed / run.failed / run.cancelled → result']:[]),
      'JSON 结果　GET /v1/runs/{runId}/result',
      '查询契约　GET '+path+'/contract',
      '异步提交　POST '+path+'/runs → 202',
      '续读事件　GET /v1/runs/{runId}/events　Last-Event-ID: <seq>'
    ].join('\n'));
    text('integrationApproval',path+'/tool-approvals');
    text('integrationContract',JSON.stringify(contract,null,2));
    el('integration').showModal();
  }
  function liveCard(app){
    const card=make('article','','card');
    const top=make('div','','row');
    const mark=make('span','','modeMark');
    mark.dataset.mode=app.mode;
    mark.append(glyph(agentStarters[app.mode]?.icon||'bot'));
    top.append(mark,make('span','已发布','liveLabel'));
    if(app.requiredToolCount>0)top.append(make('small','每轮必调 '+app.requiredToolCount+' 项'));
    const footer=make('div','','row');
    const link=make('a','独立页面 ↗');
    link.href='/apps/'+app.agentKey;link.target='_blank';link.rel='noopener';
    footer.append(link);
    if(onboarding.manageView()&&me.role==='OWNER')top.append(action('复制草稿',()=>edit(undefined,{source:app.agentKey}),'cloneDraft'));
    if(onboarding.buildView()&&me.role==='DEVELOPER')footer.append(action('修改草稿',()=>openDraft(app.agentKey)));
    if(onboarding.buildView())footer.append(action('接口',()=>accessExample(app)));
    if(onboarding.manageView())footer.append(action('编辑',()=>edit(app.agentKey)));
    footer.append(action('开始对话',()=>openApp(app),'primary'));
    card.append(top,make('h3',app.name),make('small',app.agentKey),
       make('p',app.description||agentStarters[app.mode]?.line||'已发布'),footer);
    return card;
  }
  function draftCard(row){
    const card=make('article','','card');
    const top=make('div','','row'),mark=make('span','','modeMark');
    mark.append(glyph('edit'));
    top.append(mark,make('span','草稿 v'+row.revision,'draftLabel'));
    card.append(top,make('h3',row.name),make('small',row.agentKey),
      action('继续配置',()=>edit(row.agentKey)));
    return card;
  }
  function draw(){
    const cards=el('cards'),query=value('search').toLowerCase();
    cards.replaceChildren();
    const matches=a=>(a.name+' '+a.agentKey).toLowerCase().includes(query);
    const live=new Set(apps.map(a=>a.agentKey));
    if(filter!=='draft')for(const app of apps.filter(matches))cards.append(liveCard(app));
    if(filter!=='live'&&onboarding.manageView()){
      for(const row of drafts.filter(matches)){
        if(filter==='draft'||!live.has(row.agentKey))cards.append(draftCard(row));
      }
    }
    text('agentCount',cards.childElementCount);
    for(const b of el('appFilter').children)b.setAttribute('aria-pressed',String(b.dataset.view===filter));
    if(cards.childElementCount)return;
    const empty=make('div','','emptyShelf');
    empty.append(glyph(query?'search':'bot'),make('span',query?'没有找到匹配的 Agent':
      filter==='draft'?'暂无草稿':filter==='live'?'暂无已发布的 Agent':onboarding.manageView()?'选择上方模板，创建第一个 Agent':'暂无可用的 Agent，请联系项目管理员'));
    cards.append(empty);
  }
  for(const b of el('appFilter').children)b.onclick=()=>{filter=b.dataset.view;draw();};
  return {enter,show,prepare,home,draw,lock,canReplace,saved,locate,dirty:()=>dirty,hasEditor:()=>editing};
})();

// Reuse the same approval controls as the resource and workflow pages, including server checks.
const reviewDesk=(()=>{
  const tabs={
    enroll:{title:'工具准入',path:'/admin/mcp/registrations',button:'登记外部工具',
      help:'MCP 和只读 HTTP 工具提交后，由另一位项目所有者批准，才能在 Agent 中选用。准入审批只在登记时进行，实际调用仍受对象授权和工具范围限制。',
      empty:'暂无工具登记。先在 MCP 与 Skill 中选择已配置的服务或 HTTP 操作。'},
    call:{title:'工具调用待审',path:'/admin/tool-approvals',button:'调用审批记录',
      help:'核对申请人、工具与业务对象。授权只适用于本次输入，申请人须在有效期内确认执行。',
      empty:'暂无需要你处理的调用。自己的申请和已复核的申请不会进入此列表。'},
    history:{title:'调用审批记录',path:'/admin/tool-approvals?history=true',button:'查看待审',
      help:'显示当前权限范围内最近 100 条调用申请。已批准的申请仍会在执行前核对权限与资源状态。',empty:'暂无已处理的调用。'},
    work:{title:'待我审批的工作流',path:'/admin/workflow-reviews',button:'设计审批流程',
      help:'在工作流画布中添加「人工审批」节点。通过后可执行派发工单、生成限时报告或停用调度。远程工具可在 Agent 配置中单独设置调用审批。',
      empty:'当前没有分配给你的待审流程。'},
    log:{title:'工具审批记录',path:'/admin/mcp/reviews',button:'查看工具准入',
      help:'最近 100 条工具审批记录，包含审核人、处理时间、操作及理由。',empty:'暂无工具审批记录。'}
  };
  let tab='enroll',sequence=0,rows=[];
  function draw(){
    const list=el('reviewRows');list.replaceChildren();
    if(tab==='enroll'){
      for(const row of rows){
        if(value('reviewFilter')&&value('reviewFilter')!==row.status)continue;
        list.append(registrationCard(row,()=>load(navigation)));
      }
    }else if(tab==='call'||tab==='history'){
      for(const ticket of rows)list.append(approvalFlow.card(ticket,tab==='call',()=>load(navigation)));
    }else if(tab==='work'){
      for(const row of rows)list.append(loadFlows.reviewCard(row,()=>load(navigation)));
    }else{
      for(const row of rows){
        const item=make('article','','panel');
        item.append(make('h3',row.alias+' · '+approvalLabels[row.status]),
          make('small',dateLabel(row.decidedAt)+' · '+row.decidedBy),make('p',row.reason));
        list.append(item);
      }
    }
    if(!list.children.length)list.append(make('p',tab==='enroll'&&value('reviewFilter')?
      '该状态下暂无登记记录。':tabs[tab].empty,'emptyShelf'));
  }
  async function load(visit){
    const request=++sequence;
    if(me.role==='REVIEWER'){
      if(tab!=='history')tab='call';
      for(const b of el('reviewTabs').children)b.hidden=!['call','history'].includes(b.dataset.tab);
    }
    const info=tabs[tab];
    text('reviewTitle',info.title);text('reviewHelp',info.help);text('reviewNext',info.button);
    el('reviewReturnToEditor').hidden=!workbench.hasEditor();
    el('enrollFilter').hidden=tab!=='enroll';
    for(const b of el('reviewTabs').children)b.setAttribute('aria-pressed',String(b.dataset.tab===tab));
    text('reviewRows','正在读取…');rows=[];
    try{
      const result=await api(info.path);
      if(request!==sequence||visit!==navigation)return;
      rows=result;draw();
    }catch(error){
      if(request===sequence&&visit===navigation)text('reviewRows','读取失败，请刷新重试。'+error.message);
    }
  }
  function choose(next){
    tab=next;el('reviewFilter').value='';
    return go('reviews');
  }
  // Match the exact server identifier, even when several approvals concern the same Agent.
  async function locate(type,key){
    if(running)throw Error('请等待本轮结束或停止运行后再进入审批中心。');
    if(type!=='TOOL'&&!me.admin)throw Error('当前账号无此审批权限。');
    const target={TOOL:'call',FLOW:'work',MCP:'enroll'}[type];
    if(!target)throw Error('无法定位该类型的审批。');
    const visit=navigation+1;
    await choose(target);
    if(visit!==navigation||tab!==target)return;
    const index=rows.findIndex(row=>(type==='MCP'?row.alias:type==='FLOW'?row.execution.id:row.id)===key);
    const card=index<0?null:el('reviewRows').children[index];
    if(!card){notify('该事项已变化或不再待你审批，请核对最新状态。');return;}
    card.tabIndex=-1;
    card.focus({preventScroll:true});
    card.scrollIntoView({block:'center'});
  }
  for(const b of el('reviewTabs').children)listen(b,'click',()=>choose(b.dataset.tab));
  el('reviewFilter').onchange=draw;
  listen(el('editorReview'),'click',()=>choose('enroll'));
  listen(el('reviewReturnToEditor'),'click',()=>{++navigation;show('edit');});
  listen(el('reviewNext'),'click',async()=>{
    if(tab==='call'||tab==='history')return choose(tab==='call'?'history':'call');
    if(tab==='log')return choose('enroll');
    if(tab==='work'){
      await go('flows');
      if(!el('flows').hidden)el('flowDesign').click();
    }else{
      await go('capabilities');
      if(!el('capabilities').hidden)capabilityTab(false);
    }
  });
  return {load,locate};
})();

// A transport preference is independent of the model provider's streaming capability.
const outputSettings=(()=>{
  const names={AUTO:'调用方选择',SSE:'仅流式',JSON:'仅非流式'};
  const channel={STREAM:'流式',FINAL:'结束返回',OFF:'关闭'};
  const ids=['deliveryReasoning','deliverySteps','deliveryAnswer'];
  function sync(){
    const mode=value('deliveryMode'),json=mode==='JSON';
    for(const id of ids){
      const field=el(id);
      field.querySelector('option[value=STREAM]').disabled=json;
      if(json&&field.value==='STREAM')field.value='FINAL';
    }
    const off=value('deliveryReasoning')==='OFF';
    el('deliveryGrant').hidden=off;
    el('deliveryMembers').disabled=off;
    const model=modelRows.find(row=>refOf(row)===value('modelRef'));
    text('deliverySummary',names[mode]+' · 思考 '+channel[value(ids[0])]+' / 步骤 '+channel[value(ids[1])]+' / 回答 '+channel[value(ids[2])]);
    const notes=[];
    if(!off&&!model?.config.thinking)notes.push('当前主模型未开启思考。需要在模型中心启用并选择对应版本。');
    if(!json&&value('deliveryAnswer')==='STREAM'&&model&&!model.config.streaming)notes.push('当前模型不提供增量正文，平台会在完成后发送正文。');
    notes.push(mode==='AUTO'?'调用 /invoke 时可用 ?stream=false 获取整份 JSON。':'调用 /invoke 时若指定冲突的格式，将返回 406。');
    text('deliveryHint',notes.join(' '));
  }
  function load(cfg){
    el('deliveryMode').value=cfg?.mode??'AUTO';
    el(ids[0]).value=cfg?.reasoning??'STREAM';
    el(ids[1]).value=cfg?.steps??'STREAM';
    el(ids[2]).value=cfg?.answer??'STREAM';
    el('deliveryMembers').value=(cfg?.reasoningMembers||[]).join(', ');
    sync();
  }
  function read(){
    const members=el('deliveryMembers').disabled?[]:[...new Set(value('deliveryMembers').split(/[,，\s]+/).filter(Boolean))];
    if(members.length>128||members.some(m=>!keyPattern.test(m)))throw Error('请填写最多 128 个有效的项目成员标识');
    return {mode:value('deliveryMode'),reasoning:value(ids[0]),steps:value(ids[1]),answer:value(ids[2]),reasoningMembers:members};
  }
  for(const id of [...ids,'deliveryMode','modelRef'])el(id).addEventListener('change',sync);
  return {load,read};
})();
