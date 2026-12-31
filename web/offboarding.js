'use strict';

// Platform session only. No project bearer, raw secret, or recovery preview is persisted.
function offboardingUi({box,named,field,check,modal,button,request,refresh}) {
  function link(projects){
    if(!projects.length)throw Error('尚无可用项目，请先联系管理员开通项目。');
    const options=[['','选择所属项目'],...projects.map(p=>[p.key,p.name+' · '+p.key])];
    modal('绑定个人密钥','仅绑定你本人在同一项目的同名成员密钥。办理离职时，已核验的个人密钥和关联委托将一并回收。',
      [field('project','项目',{wide:true,items:options}),
       field('token','个人成员令牌',{wide:true,type:'password',autocomplete:'off',spellcheck:false,
         hint:'请勿填写他人密钥、共享服务令牌、委托令牌或模型 API Key。已核验的原审批身份无需重复绑定。'}),
       box('id-wide',check('personal','我确认这是专供本人使用的成员密钥',false))],
      '核验并绑定',async(data,form)=>{
        if(!data.personal)throw Error('请先确认个人密钥归属。');
        try {
          await request('/link-personal-key',{project:data.project,token:data.token.trim()});
          return '个人密钥已绑定。';
        } finally {
          form.elements.token.value='';
        }
      });
  }

  function binding(projects){
    return box('id-between',named('个人密钥归属','绑定原有同名项目成员，便于离职时同时收回个人 API 访问权限。'),
      button('绑定个人密钥',()=>link(projects)));
  }

  function previewDetails(info){
    const metrics=box('id-wide ops-impact',
      named(String(info.sessions),'登录会话'),named(String(info.tickets),'项目票据'),
      named(String(info.grants.length),'项目授权'),named(String(info.keys.length),'核验密钥'));
    const affected=box('id-wide ops-affected');
    for(const grant of info.grants)
      affected.append(named(grant.project,'项目角色 · '+grant.role+(grant.enabled?'':' · 已停用')));
    for(const key of info.keys)
      affected.append(named(key.project+' / '+key.member,(key.source==='REVIEWER'?'原审批人密钥':'个人密钥')+
        ' · '+key.delegations+' 项委托'+(key.enabled?'':' · 已停用')));
    if(info.dutyProjects?.length)
      affected.append(named('值班与交接',info.dutyProjects.join('、')+' · 回收后请核对排班。'));
    if(info.superAdmin)affected.append(named('超级管理员','请先确认仍有其他可登录的超级管理员。'));
    const preserved=box('id-wide ops-preserved',named('保留独立服务凭据',
      '未核实归属的同名密钥不会自动回收。若属本人，请先在「账号安全」核验绑定，再重新预览。'));
    for(const key of info.candidates)
      preserved.append(named(key.project+' / '+key.member,'同名未核验 · '+key.delegations+' 项委托 · '+(key.enabled?'仍启用':'已停用')));
    return [metrics,affected,preserved];
  }

  async function preview(username){
    const info=await request('/admin/offboarding/preview',{username});
    if(info.username!==username)throw Error('预览对象已变化，请刷新后重试。');
    const form=modal('离职回收 · '+info.displayName,
      '将关闭账号 '+username+' 并回收相关权限。此操作不可用「启用」恢复。若只需暂停登录，请取消后选择「停用」。',
      [...previewDetails(info),field('reason','回收依据',{wide:true,minLength:4,maxLength:180,
        hint:'4 至 180 个字符。请填写交接记录或工单号，不含密码和密钥。'}),
       field('confirm','输入账号 '+username+' 确认',{wide:true,spellcheck:false,maxLength:48,autocomplete:'off'})],
      '确认离职回收',async data=>{
        if(data.confirm!==username)throw Error('输入的账号与回收对象不一致，请仔细核对。');
        if(data.reason.trim().length<4)throw Error('请填写至少 4 个字符的回收依据。');
        await request('/admin/offboarding/execute',{
          username,version:info.version,snapshot:info.snapshot,reason:data.reason.trim(),confirm:data.confirm
        });
        await refresh();
        return username+' 已离职。请核对保留凭据并检查值班安排。';
      });
    form.classList.add('ops-offboarding');
  }
  return {binding,preview};
}
