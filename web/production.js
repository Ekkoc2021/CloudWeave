'use strict';

async function loadRunOutputs(container,id) {
  const path='/v1/runs/'+id+'/outputs';
  const rows=await api(path);
  for(const r of rows) {
    container.append(action('查看 '+r.name+' 全文 · '+r.chars+' 字',async()=>{
      const item=await api(path+'/'+r.id);
      const detail=make('details');
      detail.append(make('summary','工具输出 · '+item.name),make('p',item.body,'wfOut'));
      detail.open=true;
      container.append(detail);
    }));
  }
}

// Keep the launch policy editor independent of draft and rollout state.
const loadLaunchRules=(()=>{
  const specs=[
    ['skills','nameLayerTokens','技能名称与摘要（Token）',1,4096],
    ['skills','contentLayerTokens','技能正文（Token）',1,32000],
    ['evidence','overflowChars','单条证据阈值（字符）',64,16000],
    ['evidence','summaryChars','证据节选（字符）',32,4096],
    ['mcp','threshold','MCP 连续失败次数',1,50],
    ['mcp','cooldownSeconds','MCP 冷却（秒）',1,3600]
  ];
  let revision;
  const field=(box,label,name,initial,options)=>{
    const caption=make('label',label);
    const input=make(options?'select':'input');
    input.name=name;
    input.required=true;
    if(options)for(const [v,title] of options)input.append(new Option(title,v));
    input.value=initial??'';
    caption.append(input);
    box.append(caption);
    return input;
  };
  function number(box,label,name,initial,min,max,step=1){
    return Object.assign(field(box,label,name,initial),{type:'number',min,max,step});
  }
  for(const [,name,title,min,max] of specs){
    number(el('launchLimits'),title,name,'',min,max).id='launch-'+name;
  }
  function row(group){
    const wrap=make('div',null,'grid launchRow');
    el('launch'+group).append(wrap);
    wrap.append(action('移除本行',()=>wrap.remove()));
    return wrap;
  }
  function library(k='',v={rpm:100,tpm:50000,storageMB:1024}){
    const r=row('Libraries');
    field(r,'知识库标识','kb',k);
    number(r,'每分钟检索次数','rpm',v.rpm,1,600000);
    number(r,'每分钟输入 Token','tpm',v.tpm,1,1000000000);
    number(r,'正文容量（MB）','storageMB',v.storageMB,.001,1000000,.001);
  }
  function team(user='',name=''){
    const r=row('Teams');
    field(r,'成员标识','user',user);
    field(r,'团队标识','team',name);
  }
  function route(v={}){
    const r=row('Routes');
    field(r,'认证渠道','channel',v.channel||'KEY',[
      ['KEY','成员密钥'],['ENTERPRISE','企业身份'],['DELEGATED','限时委托'],['BOOTSTRAP','部署身份']]);
    const mode=field(r,'匹配条件','mode',v.peer?'peer':v.team?'team':'default',
      [['peer','指定成员'],['team','指定团队'],['default','渠道默认']]);
    const selector=field(r,'成员或团队标识','match',v.peer||v.team);
    const sync=()=>{selector.required=mode.value!=='default';selector.disabled=!selector.required;};
    mode.addEventListener('change',sync);
    sync();
    const choices=apps.map(a=>[a.agentKey,a.name+' · '+a.agentKey]);
    if(v.agent&&!choices.some(([k])=>k===v.agent))choices.push([v.agent,v.agent+' · 请检查发布状态']);
    field(r,'已发布应用','agent',v.agent||'',[['','请选择应用'],...choices]);
  }
  async function load(){
    const {config,revision:rev}=await api('/admin/launch');
    revision=rev;
    const {libraries,teams,routes}=config;
    for(const [kind,k] of specs)el('launch-'+k).value=config[kind][k];
    for(const group of ['Libraries','Teams','Routes'])el('launch'+group).replaceChildren();
    Object.entries(libraries).forEach(([k,v])=>library(k,v));
    Object.entries(teams).forEach(([k,v])=>team(k,v));
    routes.forEach(route);
    text('launchTitle','生产准入 · v'+rev);
    text('launchSummary',Object.keys(libraries).length+' 个库 · '+Object.keys(teams).length+' 名成员 · '+routes.length+' 条路由');
    el('launchForm').hidden=false;
  }
  function collect(group){
    return [...el('launch'+group).children].map(r=>Object.fromEntries(
      [...r.querySelectorAll('input,select')].map(i=>[i.name,i.type==='number'?Number(i.value):i.value.trim()])));
  }
  function unique(rows,convert){
    const values=rows.map(convert);
    if(values.length!==new Set(values.map(([k])=>k)).size)throw Error('知识库或成员标识重复');
    return Object.fromEntries(values);
  }
  listen(el('launchForm'),'submit',async()=>{
    const config={skills:{},evidence:{},mcp:{},
      libraries:unique(collect('Libraries'),({kb,...limits})=>[kb,limits]),
      teams:unique(collect('Teams'),({user,team})=>[user,team]),
      routes:collect('Routes').map(({mode,match,...v})=>mode==='default'?v:{...v,[mode]:match})};
    for(const [kind,k] of specs)config[kind][k]=Number(value('launch-'+k));
    await api('/admin/launch','PUT',{expectedRevision:revision,enabled:true,config});
    await load();
    notify('生产准入策略已发布');
  });
  listen(el('addLibrary'),'click',()=>library());
  listen(el('addRoute'),'click',()=>route());
  listen(el('addTeam'),'click',()=>team());
  listen(el('launchReload'),'click',load);
  return load;
})();

const loadProduction=(()=>{
  const labels={maxChars:'最长输入（字符）',overflowChars:'工具结果外置阈值（字符）',
    summaryChars:'结果节选（字符）',retentionMinutes:'结果与报告保存（分钟）',approvalSeconds:'单次审批时限（秒）'};
  const status={ACTIVE:'灰度中',PROMOTED:'已全量',STOPPED:'手动停止',TRIPPED:'错误率回退',SUPERSEDED:'已被发布替代'};
  const box=el('guardNumbers');
  let head=0,loaded,instance,requestId=0;
  for(const [k,v] of Object.entries(labels)){
    const label=make('label',v), input=make('input');
    input.id='guard-'+k;
    input.type='number';
    input.required=true;
    label.append(input);
    box.append(label);
  }
  const lines=id=>[...new Set(value(id).split(/\r?\n/).map(s=>s.trim()).filter(Boolean))];
  async function guard(){
    const data=await api('/admin/guard');
    head=data.revision;
    text('guardTitle','项目防护 · v'+head);
    text('boxStatus',data.boxRegistered?'已登记专用工具箱':'未登记隔离端点');
    for(const k of Object.keys(labels)) el('guard-'+k).value=data.config[k];
    el('riskWords').value=data.config.blockedTerms.join('\n');
    el('riskTools').value=data.config.deniedTools.join('\n');
    el('riskMode').value=data.config.injection;
    el('boxEnabled').checked=data.config.isolatedTools;
    el('boxEnabled').disabled=!data.boxRegistered;
    el('guardForm').hidden=false;
  }
  listen(el('guardForm'),'submit',async()=>{
    const config=Object.fromEntries(Object.keys(labels).map(k=>[k,Number(value('guard-'+k))]));
    Object.assign(config,{injection:value('riskMode'),blockedTerms:lines('riskWords'),
      deniedTools:lines('riskTools'),isolatedTools:el('boxEnabled').checked});
    await api('/admin/guard','PUT',{enabled:true,expectedRevision:head,config});
    await guard();
    notify('防护策略已生效');
  });
  async function refreshInstance(){
    el('instancePanel').hidden=true;
    const r=await fetch('/admin/instance',{headers:{Authorization:'Bearer '+token},cache:'no-store',redirect:'error'});
    if(r.status===403)return;
    if(!r.ok)throw Error('读取副本状态失败');
    instance=await r.json();
    text('instanceDescription',instance.instance+' · '+(instance.draining?'已摘流':'提供服务')+' · 在途执行 '+instance.activeWorkers);
    const metrics=await api('/admin/instance/runtime');
    const hints=metrics.signals;
    const mode=hints.connected?'已连接':hints.enabled?'回退轮询':'轮询';
    el('instanceDescription').append(' · 事件通知 '+mode+' · 唤醒 '+hints.awakenings+' · 丢弃 '+hints.dropped+
      ' · 连接获取 '+metrics.dbAcquires+' 次 · 累计等待 '+Math.round(metrics.dbAcquireMs)+' ms · 超时 '+metrics.dbTimeouts);
    text('drainAction',instance.draining?'恢复接流':'摘流');
    el('instancePanel').hidden=false;
  }
  listen(el('drainRefresh'),'click',refreshInstance);
  listen(el('drainAction'),'click',async()=>{
    if(!confirm('确认更改当前实例接流状态？'))return;
    await api('/admin/instance','PUT',{instance:instance.instance,draining:!instance.draining});
    await refreshInstance();
  });
  function card(label,id,metrics) {
    const c=make('article','','card');
    c.append(make('h3',label),make('small',id||'请先发布基础版'));
    if(metrics)c.append(make('p','成功 '+metrics.ok+'　失败 '+metrics.failed+'　在途 '+metrics.running));
    return c;
  }
  async function rollout(){
    const key=value('rollKey'), seq=++requestId;
    loaded=null;
    el('rollActions').replaceChildren();
    el('rollState').replaceChildren();
    releaseChecks.setup('rollEvidence',null);
    if(!key)return text('rollVersion','请先发布一个应用');
    const [draft,view]=await Promise.all([api('/admin/agents/'+key),api('/admin/rollouts/'+key)]);
    if(seq!==requestId)return;
    const r=view.rollout, active=r?.status==='ACTIVE';
    releaseChecks.setup('rollEvidence',draft);
    loaded={key,draftRevision:draft.revision,expectedDeploymentVersion:draft.deploymentVersion,expectedVersion:r?.version||0};
    text('rollVersion','草稿 v'+draft.revision+' · '+(r?status[r.status]+' · v'+r.version:'未发起'));
    const bounds=draft.canaryLimits;
    el('rollWeight').max=bounds?.maxPercent??99;
    el('rollMin').min=bounds?.minimum??1;
    el('rollMax').max=bounds?.maxError??100;
    el('rollWeight').value=active?r.percent:Math.min(10,+el('rollWeight').max);
    el('rollMin').value=active?r.minimum:Math.max(20,+el('rollMin').min);
    el('rollMax').value=active?r.maxError:Math.min(10,+el('rollMax').max);
    if(bounds)el('rollState').append(make('p','灰度上限 '+bounds.maxPercent+'% · 至少 '+bounds.minimum+' 个样本 · 错误率阈值最高 '+bounds.maxError+'%'));
    el('rollMin').disabled=el('rollMax').disabled=active;
    el('rollState').append(card('当前线上版本',draft.activeId));
    if(r)el('rollState').append(card('试验稳定组',r.stable,view.stable),
      card('试验候选组 · '+r.percent+'%',r.candidate,view.candidate));
    const actions=active?{WEIGHT:'调整比例',STOP:'停止灰度',PROMOTE:'提升为全量'}:{START:'发起灰度'};
    for(const [cmd,label] of Object.entries(actions)){
      el('rollActions').append(action(label,async()=>{
        if(!loaded||loaded.key!==key||!confirm('确认'+label+'？'))return;
        const {draftRevision,expectedVersion,expectedDeploymentVersion}=loaded;
        const visit=navigation;
        try {
          await api('/admin/rollouts/'+key,'PUT',{action:cmd,draftRevision,expectedVersion,expectedDeploymentVersion,
            evidence:['START','PROMOTE'].includes(cmd)?releaseChecks.evidence('rollEvidence'):undefined,
            percent:Number(value('rollWeight')),minimum:Number(value('rollMin')),maxError:Number(value('rollMax'))});
        } catch (error) {
          if(await qualityCenter.blocked(error,key,visit))return;
          throw error;
        }
        if(visit!==navigation)return;
        await rollout();
      },cmd==='START'?'primary':''));
    }
    el('rollActions').append(action('刷新样本',rollout));
  }
  listen(el('rollKey'),'change',rollout);
  return async()=>{
    const chosen=value('rollKey');
    await refresh();
    optionList('rollKey',apps.map(a=>[a.agentKey,a.name+' · '+a.agentKey]),apps.some(a=>a.agentKey===chosen)?chosen:null);
    await rollout();
    if(me.role==='OWNER')await Promise.all([guard(),refreshInstance(),loadLaunchRules()]);
  };
})();
