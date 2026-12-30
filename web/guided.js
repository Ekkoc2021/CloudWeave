'use strict';

/**
 * Build a new draft only. No publisher, probe, prompt generator, browser storage or token input.
 * The server owns resource validation and draft CAS. A failed handoff never retries a write.
 */
const guided = (() => {
  const templates = {
    ...agentStarters,
    AGENT:{...agentStarters.AGENT, name:'业务查询助手', sample:'请按已授权的范围查询，并说明数据来源。',
      prompt:'你是业务查询助手。只根据授权工具的实际结果作答，缺少必要信息时先追问，不猜测工单状态或处理时限。'}
  };
  const demo = {
    name:'专线报障分诊 · 演示',
    prompt:'你是专线报障分诊助手。只处理合成演练。根据用户提供的现象梳理影响范围、需要补充的信息和下一步排查建议。不得声称已查询系统或已派单，不承诺恢复时间。已有信息不要重复询问。',
    sample:'合成演练。西区专线从 09:20 开始无法访问业务，备用链路正常。报障前还要收集什么信息？'
  };
  const steps = ['确定任务','选择能力','检查配置'];
  const destinations = {models:'模型中心',kb:'知识库',capabilities:'MCP 与 Skill'};
  const dialog = make('dialog');
  dialog.id = 'guided';
  dialog.setAttribute('aria-labelledby','gdTitle');
  document.body.append(dialog);
  const rail = make('ol','','gdRail');
  const content = make('div','','gdBody');
  const note = make('div','','gdAlert');
  note.id='gdIssue';
  note.setAttribute('role','alert');
  const footer = make('div','','gdFooter');
  const form = make('form');
  const title = make('h2','分步创建 Agent');
  title.id = 'gdTitle';
  const dismiss = button('gdClose','关闭',close);
  const header = make('div','','gdHead');
  header.append(title,dismiss);
  const scroller = make('div','','gdScroll');
  scroller.append(content,note);
  form.append(scroller,footer);
  dialog.append(header,rail,form);
  let current, suspended;

  function button(id,label,fn,cls) {
    const node=make('button',label,cls);
    node.type='button';
    if(id)node.id=id;
    node.onclick=fn;
    return node;
  }
  function label(text,control,hint) {
    const row=make('label',text);
    row.append(control);
    if(hint)row.append(make('small',hint));
    return row;
  }
  function field(id,initial,limit,onChange,rows) {
    const node=make(rows?'textarea':'input');
    if(rows)node.rows=rows;
    node.id=id;
    node.required=true;
    node.maxLength=limit;
    node.value=initial;
    node.oninput=()=>onChange(node.value);
    return node;
  }
  function inline(...nodes) {
    const row=make('div','','gdPair');
    row.append(...nodes);
    return row;
  }
  function dropdown(id,options,selected,onChange) {
    const node=make('select');
    node.id=id;
    for(const [key,title] of options)node.add(new Option(title,key));
    node.value=selected;
    node.onchange=()=>onChange(node.value);
    return node;
  }
  function card(title,description) {
    const box=make('div','','gdBox');
    box.append(make('strong',title),make('small',description));
    return box;
  }
  function warn(reason,destination,id) {
    return Object.assign(new Error(reason),{destination,id});
  }
  function active(s) {
    return s===current && me===s.owner && navigation===s.visit && dialog.open;
  }
  function close() {
    current=null;
    suspended?.remove();
    suspended=null;
    if(dialog.open)dialog.close();
    content.replaceChildren();
    footer.replaceChildren();
    note.replaceChildren();
  }
  dialog.oncancel=e=>{
    e.preventDefault();
    if(!current?.saving)close();
  };
  function lock(s,loading) {
    form.inert=s.busy=loading;
    dismiss.disabled=s.saving;
    dialog.setAttribute('aria-busy',String(loading));
  }
  function issue(s,error) {
    note.hidden=false;
    note.replaceChildren(make('span',error.message));
    if(error.destination){
      note.append(button('gdRepair','前往'+destinations[error.destination],()=>repair(s,error.destination)));
    }
    if(error.id)el(error.id)?.focus();
    note.scrollIntoView({block:'nearest'});
  }

  // A detour to create a resource keeps form values in this page's memory only.
  function repair(s,id) {
    if(!active(s)||s.busy)return;
    close();
    const banner=make('div','','gdReturn');
    const back=button('gdResume','返回创建向导',null,'primary');
    listen(back,'click',()=>open({resume:s}));
    banner.append(make('span','资源就绪后返回。向导内容仅在本次页面内保留。'),back,
        button('','放弃',close));
    el('topline').after(banner);
    suspended=banner;
    go(id).catch(error=>{if(suspended===banner)notify(error.message);});
  }
  function session(mode,prompt,isDemo) {
    const base=isDemo?demo:templates[mode];
    const title=prompt.split(/[，。！？\n]/)[0].replace(/^你是(一名|一个)?/,'').trim();
    return {owner:me, step:0, mode, name:title.slice(0,32)||base.name,
      key:(isDemo?'line-demo-':'agent-')+crypto.randomUUID().slice(0,8),
      instructions:prompt||base.prompt, sample:prompt?'请介绍你可以提供的帮助。':base.sample,
      fields:new Map(), selected:new Map(), kb:'', model:null, approval:'SINGLE', saving:false};
  }
  function open({mode='CHAT',prompt='',demo:isDemo=false,resume}={}) {
    if(!me?.admin)throw Error('需要应用管理权限');
    if(running||workbench.dirty())throw Error('请先结束运行或保存当前编辑中的草稿');
    if(current?.saving)return;
    if(resume && me!==resume.owner)return;
    if(isDemo){mode='CHAT';prompt='';}
    if(!Object.hasOwn(templates,mode))mode='CHAT';
    const s=resume||session(mode,prompt.trim(),isDemo);
    // Re-enter through the resource-loading step. A resume never submits a prior plan.
    if(resume)s.step=0;
    close();
    current=s;
    s.visit=navigation;
    lock(s,false);
    paint(s);
    dialog.showModal();
    if(isDemo||resume)return advance(s,isDemo);
    el('gdName').focus();
  }

  // Only explicit, enabled revisions from configured, allowlisted providers are suggested.
  // The deployment's built-in chat route is a separate choice (null modelRef).
  async function dependencies(s) {
    const wantsKb=['RAG','COMPOSED'].includes(s.mode);
    const wantsTools=['AGENT','COMPOSED'].includes(s.mode);
    const [models,providers,drafts,bases,documents,names,parameters,registrations]=await Promise.all([
      api('/admin/models'),api('/admin/models/providers'),api('/admin/agents'),
      wantsKb?api('/admin/knowledge-bases'):[],wantsKb?api('/admin/knowledge-bases/documents'):[],
      wantsTools?api('/admin/tools'):[],wantsTools?api('/admin/tools/parameters'):{},
      wantsTools?api('/admin/mcp/registrations'):[]
    ]);
    const available=providers.filter(p=>p.configured&&p.kind==='CHAT');
    const options=models.filter(row=>row.enabled && row.config.kind==='CHAT' &&
      available.some(p=>p.alias===row.config.provider&&p.allowedModels.includes(row.config.model)))
      .map(row=>({id:refOf(row), name:row.config.name+' · '+refOf(row), tools:row.config.tools,
        current:row.revision===row.head}));
    const fallback=available.find(p=>p.alias==='chat');
    if(fallback)options.push({id:'',name:'部署默认 · '+fallback.allowedModels.join(' / '),tools:true,current:true});
    const indexes=bases.map(row=>({id:row.kb,count:documents.filter(doc=>doc.kb===row.kb&&doc.chunks>0).length}))
      .filter(row=>row.count>0);
    const tools=[];
    for(const name of names) {
      if(name==='current_date')tools.push({name,summary:'读取今天的日期',fields:[]});
      else if(Object.hasOwn(parameters,name)){
        const item=registrations.find(r=>r.alias===name&&r.status==='APPROVED');
        const required=item?.contract?.inputSchema?.required||[];
        tools.push({name,summary:item?.config?.purpose||'已登记的外部查询',remote:true,
          fields:[...new Set([parameters[name],...required])]});
      }
    }
    return {options,indexes,tools,drafts};
  }
  function effective(s) {
    const tools=['AGENT','COMPOSED'].includes(s.mode)?Array.from(s.selected.values()):[];
    const fields=[...new Set(tools.flatMap(t=>t.fields))];
    const remote=tools.filter(t=>t.remote);
    const kb=['RAG','COMPOSED'].includes(s.mode)?s.kb:'';
    const history=['CHAT','COMPOSED'].includes(s.mode)?2:0;
    return {tools,fields,remote,kb,history};
  }
  function choice(s,mode) {
    const old=templates[s.mode], next=templates[mode];
    for(const [key,attr] of [['name','name'],['instructions','prompt'],['sample','sample']]){
      if(s[key]===old[attr])s[key]=next[attr];
    }
    s.mode=mode;
    paint(s);
    el('gdMode'+mode).focus();
  }
  function intro(s) {
    const cards=make('div','','gdModes');
    for(const [mode,t] of Object.entries(templates)){
      const tile=button('gdMode'+mode,'',()=>choice(s,mode));
      tile.setAttribute('aria-pressed',String(mode===s.mode));
      tile.append(make('b',t.title),make('small',t.line));
      cards.append(tile);
    }
    const name=field('gdName',s.name,80,v=>s.name=v);
    const id=field('gdKey',s.key,64,v=>s.key=v);
    const prompt=field('gdPrompt',s.instructions,8000,v=>s.instructions=v,4);
    content.append(cards,inline(label('给助手起名',name),label('应用标识',id,'用于接口路径。默认生成唯一标识。')),
      label('系统指令',prompt,'说明它负责什么、依据什么作答、缺少信息怎么办。请勿填写密钥。'));
  }
  function availableModels(s) {
    const requireTools=s.mode==='AGENT'||effective(s).tools.length>0;
    return s.catalog.options.filter(option=>!requireTools||option.tools);
  }
  function resources(s) {
    const models=availableModels(s);
    const options=models.map(m=>[m.id,m.name]);
    const selected=models.find(m=>m.id===s.model);
    if(!selected)options.unshift(['?','请选择可用模型']);
    const model=dropdown('gdModel',options,selected?.id??'?',v=>s.model=v==='?'?null:v);
    content.append(label('对话模型',model,'优先选择已启用版本。生成费用和数据范围由实际使用的模型决定。'));
    if(!models.length){
      content.append(card('没有可用的对话模型',s.mode==='AGENT'||effective(s).tools.length?
        '请在模型中心启用支持工具调用的 CHAT 模型。':'请先配置服务凭据，再在模型中心启用 CHAT 模型。'),
        button('gdFixModel','前往模型中心',()=>repair(s,'models')));
    }
    if(['RAG','COMPOSED'].includes(s.mode)){
      const bases=s.catalog.indexes.map(row=>[row.id,row.id+' · '+row.count+' 篇文档']);
      bases.unshift(['',s.mode==='RAG'?'请选择有内容的知识库':'暂不使用知识库']);
      content.append(label('知识库',dropdown('gdKb',bases,s.kb,k=>s.kb=k),
        '只展示已有可用文档的库。最多取 3 个相关片段，无证据时拒答。'));
      if(bases.length===1)content.append(button('gdFixKb','前往知识库导入文档',()=>repair(s,'kb')));
    }
    if(['AGENT','COMPOSED'].includes(s.mode))toolPanel(s);
  }
  function toolPanel(s) {
    const list=make('div','','gdToolList');
    for(const tool of s.catalog.tools){
      const item=make('label');
      const check=make('input');
      check.type='checkbox';
      check.value=tool.name;
      check.checked=s.selected.has(tool.name);
      check.disabled=tool.remote&&me.role!=='OWNER';
      check.onchange=()=>{
        if(check.checked)s.selected.set(tool.name,tool);
        else s.selected.delete(tool.name);
        paint(s);
        Array.from(content.querySelectorAll('.gdToolList input')).find(n=>n.value===tool.name)?.focus();
      };
      const line=make('span');
      line.append(make('b',tool.name),make('small',check.disabled?'外部工具由项目所有者配置审批':tool.summary));
      item.append(check,line);
      list.append(item);
    }
    content.append(card('工具 · 选中的工具每轮必调','适合固定查询。按需调用、沙盒和子应用请转入专家编辑器。'),list,
      button('gdFixTools','登记或复核工具',()=>repair(s,'capabilities')));
    const {fields,remote}=effective(s);
    if(!remote.length)return;
    content.append(label('外部工具审批',dropdown('gdApproval',[['SINGLE','单人审批'],['DUAL','双人复核']],
      s.approval,v=>s.approval=v),'写入新应用的调用策略。有效期 15 分钟，实际期限还受项目限制。'));
    const data=make('div','','gdParams');
    for(const [i,k] of fields.entries()){
      const node=field('gdField'+i,s.fields.get(k)||'',512,v=>s.fields.set(k,v));
      node.dataset.field=k;
      node.placeholder=k==='workOrderId'?'例如 WO-21':'测试值或 JSON';
      data.append(label(k,node));
    }
    content.append(card('必填参数 · 仅用于预检','自动声明参数名。使用合成值，示例不会写入草稿。'),data);
  }

  function summary(s) {
    const {spec}=s.plan;
    content.append(card('预检通过 · 尚未保存','已通过平台配置检查，未请求模型、检索文档或执行工具。发布前仍需独立核对成员授权和实际效果。'));
    const summary=make('dl','','gdSummary');
    const row=(name,v)=>summary.append(make('dt',name),make('dd',v));
    row('应用',spec.name+' · '+s.key);
    row('模板',templates[spec.mode].title);
    row('模型',s.catalog.options.find(m=>m.id===s.model).name);
    if(spec.knowledgeBase)row('知识库',spec.knowledgeBase+' · 最多 3 个片段');
    if(spec.tools.length)row('必调工具',spec.tools.join('、'));
    if(s.plan.policy)row('调用审批',(s.approval==='DUAL'?'双人复核':'单人审批')+' · 最长 15 分钟');
    if(spec.inputNames.length)row('声明参数',spec.inputNames.join('、'));
    row('返回策略','支持流式和整包。保留执行步骤，关闭模型思考输出。');
    row('运行边界',spec.timeoutSeconds+' 秒超时 · '+(spec.historyTurns?'最近 2 轮，便于理解追问':'不带入历史，减少上下文干扰'));
    content.append(summary,card('接下来怎么做','保存后在编辑器复查，点击「保存并发布」才会申请上线。需要自定义容错、记忆、Skill 或调用策略可转入专家编辑器。'));
  }

  function paint(s) {
    note.hidden=true;
    rail.replaceChildren(...steps.map((name,i)=>{
      const item=make('li');
      item.append(make('span',i<s.step?'✓':String(i+1)),make('b',name));
      if(i===s.step)item.setAttribute('aria-current','step');
      if(i<s.step)item.className='gdDone';
      return item;
    }));
    content.replaceChildren();
    if(!s.step)intro(s);
    else if(s.step===1)resources(s);
    else summary(s);
    footer.replaceChildren();
    if(s.step)footer.append(button('gdBack','上一步',()=>{s.step--;paint(s);}));
    if(s.step===2)footer.append(button('gdExpert','转入专家编辑器',()=>handoff(s,false)));
    const next=button('gdNext',['下一步','预检配置','保存为新草稿'][s.step],null,'primary');
    next.type='submit';
    footer.append(next);
    scroller.scrollTop=0;
  }

  function plan(s) {
    const {tools,kb,remote,history,fields}=effective(s);
    if(s.mode==='RAG'&&!kb)throw warn('请选择已导入文档的知识库。','kb','gdKb');
    if(s.mode==='AGENT'&&!tools.length)throw warn('至少勾选一个工具。若需要其他工具，请先登记并完成复核。','capabilities');
    if(!availableModels(s).some(m=>m.id===s.model)){
      throw warn('请选择已启用且支持当前能力的对话模型。','models','gdModel');
    }
    if(tools.length>4)throw warn('每轮最多调用 4 次。请减少工具，按需工具请在专家编辑器配置。');
    if(remote.length&&s.owner.role!=='OWNER')throw warn('外部工具需项目所有者配置。');
    if(fields.length>32)throw warn('必填参数超过 32 个，请减少工具。');
    const inputs=Object.fromEntries(fields.map((key,i)=>{
      const v=(s.fields.get(key)||'').trim();
      if(!v)throw warn('请为 '+key+' 填写合成测试值。',null,'gdField'+i);
      return [key,v];
    }));
    const names=tools.map(t=>t.name);
    return {
      spec:{name:s.name,mode:s.mode,instructions:s.instructions,description:'',modelRef:s.model||null,
        historyTurns:history,timeoutSeconds:60,topK:3,knowledgeBase:kb||null,
        tools:names,requiredTools:names,inputNames:fields,limits:{historyChars:12000,toolCalls:4},
        apiOutput:{mode:'AUTO',steps:'STREAM',reasoning:'OFF',answer:'STREAM',reasoningMembers:[]}},
      policy:remote.length?{expectedRevision:0,ttlSeconds:900,rules:remote.map(t=>({tool:t.name,mode:s.approval}))}:null,
      sample:{message:s.sample,inputs}
    };
  }
  function validateIdentity(s) {
    s.name=s.name.trim();
    s.key=s.key.trim();
    s.instructions=s.instructions.trim();
    if(!s.name)throw warn('请输入名称。',null,'gdName');
    if(!keyPattern.test(s.key))throw warn('标识以小写字母开头，仅含小写字母、数字、点、短横线和下划线。',null,'gdKey');
    if(!s.instructions)throw warn('请先写出助手要完成的任务。',null,'gdPrompt');
  }
  async function advance(s,direct=false) {
    if(!active(s)||s.busy)return;
    note.hidden=true;
    try {
      if(!s.step)validateIdentity(s);
      lock(s,true);
      const next=el('gdNext');
      next.textContent=s.step===0?'读取资源…':s.step===1?'正在预检…':'正在保存…';
      if(s.step<=1){
        const catalog=await dependencies(s);
        if(!active(s))return;
        if(catalog.drafts.some(d=>d.agentKey===s.key)){
          s.step=0;
          paint(s);
          throw warn('应用标识已存在，请换一个标识。原草稿没有变化。',null,'gdKey');
        }
        s.catalog=catalog;
        if(s.step===0){
          if(s.model===null)s.model=availableModels(s).find(m=>m.current)?.id??null;
          if(s.mode==='RAG'&&!s.kb&&catalog.indexes.length===1)s.kb=catalog.indexes[0].id;
          s.step=1;
          paint(s);
          if(!direct)return;
        }
        const {tools,kb}=effective(s);
        if(kb&&!catalog.indexes.some(i=>i.id===kb)){
          s.kb='';
          paint(s);
          throw warn('当前知识库不可用，请重新选择。','kb');
        }
        if(tools.some(t=>!catalog.tools.some(latest=>latest.name===t.name &&
            JSON.stringify(latest.fields)===JSON.stringify(t.fields)))){
          s.selected.clear();
          paint(s);
          throw warn('工具或参数已变化，请重新勾选并核对。','capabilities');
        }
        s.plan=plan(s);
        const {spec,sample}=s.plan;
        await api('/admin/agents/'+s.key+'/preflight','POST',{spec,sample});
        if(!active(s))return;
        s.step=2;
        paint(s);
        if(!direct)return;
      }
      const {spec,policy}=s.plan;
      s.saving=true;
      lock(s,true);
      const data={expectedRevision:0,spec};
      const path='/admin/agents/'+s.key;
      if(policy)await api(path+'/configured-draft','PUT',{...data,policy});
      else await api(path,'PUT',data);
      if(active(s))await handoff(s,true);
    } catch(error) {
      if(!active(s))return;
      if(error.status===409){
        s.step=0;
        paint(s);
        error=warn('标识或配置发生冲突，请回工作台核对草稿，未覆盖已有版本。',null,'gdKey');
      }else if(s.saving&&!error.status){
        error=warn('保存结果未知。请先在工作台核对 '+s.key+'，避免创建重复草稿。');
      }else if(!error.destination&&error.status){
        error=warn(error.message+'。请检查资源、权限和参数后重试。');
      }
      s.saving=false;
      lock(s,false);
      issue(s,error);
    } finally {
      if(active(s)){
        lock(s,false);
        el('gdNext').textContent=['下一步','预检配置','保存为新草稿'][s.step];
      }
    }
  }

  function fillEditor(s) {
    const {spec,policy}=s.plan;
    const offered=new Set(Array.from(el('tools').querySelectorAll('.toolEnabled'),node=>node.value));
    const versions=Array.from(el('modelRef').options,option=>option.value);
    if(spec.tools.some(tool=>!offered.has(tool))||!versions.includes(spec.modelRef||''))return false;
    for(const attr of ['key','name','instructions','historyTurns','timeoutSeconds']){
      el(attr).value=attr==='key'?s.key:spec[attr];
    }
    el('modelRef').value=spec.modelRef||'';
    el('useKnowledge').checked=!!spec.knowledgeBase;
    el('knowledgeBase').value=spec.knowledgeBase||'';
    el('inputNames').value=spec.inputNames.join(',');
    outputSettings.load(spec.apiOutput);
    switchMode();
    for(const node of el('tools').querySelectorAll('.toolEnabled')){
      node.checked=spec.tools.includes(node.value);
      node.dispatchEvent(new Event('change'));
    }
    for(const node of el('tools').querySelectorAll('.toolRequired')){
      node.checked=spec.requiredTools.includes(node.value);
    }
    for(const node of el('ruleList').querySelectorAll('select')){
      const match=policy?.rules.find(r=>node.getAttribute('aria-label')===r.tool+' 调用策略');
      if(match){
        node.value=match.mode;
        node.dispatchEvent(new Event('change'));
      }
    }
    el('name').dispatchEvent(new Event('input',{bubbles:true}));
    return true;
  }
  async function handoff(s,saved) {
    if(!active(s))return;
    close();
    const nextVisit=navigation+1;
    try {
      if(saved)await edit(s.key);
      else await edit(undefined,{mode:s.mode,prompt:s.instructions});
      if(nextVisit!==navigation||s.owner!==me||el('edit').hidden)return;
      if(!saved&&!fillEditor(s)){
        // Only the just-created, empty starter is on screen here. Never fall back to
        // a different model or silently remove a required tool after a resource change.
        workbench.saved();
        await open({resume:s});
        if(active(s))issue(s,warn('编辑器资源已变化，请核对模型与工具后重新预检。'));
        return;
      }
      if(saved)el('basicView').click();
      el('testMessage').value=s.sample;
      el('testInputs').value=JSON.stringify(s.plan.sample.inputs,null,2);
      el('debugParams').open=!!s.plan.spec.inputNames.length;
      text('studioStatus',saved?'草稿已保存。先核对测试消息与授权，再发布后试跑。':'已带入预检配置，尚未保存。');
      notify(saved?'已创建草稿 · 未发布。核对后可保存并发布。':'已带入专家编辑器，尚未保存。');
    }catch(error){
      if(nextVisit!==navigation||s.owner!==me)return;
      notify(saved?'已保存 '+s.key+'，编辑器加载失败。请在工作台查看草稿。':error.message);
    }
  }
  form.onsubmit=e=>{
    e.preventDefault();
    if(current)advance(current);
  };
  return {open,close};
})();
