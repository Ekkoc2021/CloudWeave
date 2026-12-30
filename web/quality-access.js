'use strict';

// The server resolves a saved grant and draft. The browser supplies no role or scope.
async function qualityAccess(root,key,draft,active) {
  root.replaceChildren();
  const panel=make('div','','qaPanel qaAccess');
  root.append(panel);
  panel.append(make('h2','发布前权限预演'));
  if(me.role!=='OWNER'){
    panel.append(make('p','仅项目所有者可选择成员并预演其权限。'));
    return;
  }
  panel.append(make('p','按已保存的草稿和当前授权检查一次新对话。不会发起模型请求、检索文档、调用工具或创建审批单。'));
  const form=make('form'),grid=make('div','','qaGrid'),actions=make('div','','qaActions');
  const result=make('div');
  result.id='qaAccessResult';
  result.setAttribute('aria-live','polite');
  function field(id,title,node){
    const label=make('label',title);
    node.id=id;
    label.append(node);
    grid.append(label);
    return node;
  }
  const member=field('qaSubject','项目成员',make('select'));
  member.required=true;
  const message=field('qaAccessMessage','模拟消息',make('input'));
  message.required=true;
  message.maxLength=16000;
  message.value='请检查这条合成业务请求的访问权限';
  const fields=new Map();
  for(const name of draft.spec.inputNames||[]){
    const node=field('qaAccessField'+fields.size,name,make('input'));
    node.maxLength=512;
    node.dataset.input=name;
    node.placeholder=name==='workOrderId'?'例如 WO-21':'文本或嵌套 JSON，留空不传';
    fields.set(name,node);
  }
  const submit=make('button','开始预演','primary'), refresh=make('button','更新成员');
  submit.type='submit';
  refresh.type='button';
  actions.append(submit,refresh);
  form.append(grid,actions);
  panel.append(form,result);
  const state={KEY_ACTIVE:'密钥有效',NO_KEY:'无有效密钥',EXPIRED:'密钥过期',
    IDP_REQUIRED:'企业身份',DISABLED:'已停用'};
  const labels={PASS:'通过',BLOCK:'拒绝',APPROVAL:'待审批',HIDDEN:'可选工具隐藏',NOTICE:'待核验'};
  let members=[],epoch=0;
  function clear(){
    epoch++;
    result.replaceChildren();
  }
  async function load(){
    const last=member.value;
    clear();
    member.disabled=submit.disabled=true;
    member.replaceChildren(new Option('加载成员…',''));
    const list=await api('/admin/quality/subjects');
    if(!active())return;
    members=list;
    member.replaceChildren(new Option(list.length?'请选择成员':'请先在访问权限中创建成员',''));
    for(const row of list){
      member.add(new Option(row.member+' · '+row.role+' · '+state[row.credential],row.member));
    }
    if(list.some(row=>row.member===last))member.value=last;
    member.disabled=submit.disabled=!list.length;
  }
  form.addEventListener('input',clear);
  listen(refresh,'click',load);
  listen(form,'submit',async()=>{
    clear();
    const attempt=epoch;
    const target=members.find(row=>row.member===member.value);
    if(!target||!message.value.trim())throw Error('请先选择成员并填写模拟消息');
    const inputs=Object.fromEntries([...fields].filter(([,n])=>n.value.trim()).map(([k,n])=>[k,n.value]));
    const report=await api('/admin/agents/'+key+'/access-preview','POST',{
      member:target.member,expectedMemberVersion:target.version,expectedRevision:draft.revision,
      message:message.value,inputs
    });
    if(!active()||attempt!==epoch)return;
    const status={ALLOW:'授权检查通过',REVIEW:'需先审批',DENY:'存在阻断项'};
    const summary=make('h3',status[report.verdict]);
    summary.dataset.verdict=report.verdict;
    result.append(summary,make('small','草稿 v'+report.revision+' · 成员 v'+report.subject.version+
      ' · 调用策略 v'+report.policyRevision+' · 安全策略 v'+report.guardRevision));
    if(report.reviewers){
      result.append(make('p','审批人数 '+report.reviewers+(report.ownerRequired?' · 需项目所有者复核':'')+
        ' · 有效期 '+report.approvalSeconds+' 秒'));
    }
    const list=make('ul');
    for(const row of report.checks){
      const line=make('li');
      line.dataset.code=row.code;
      line.dataset.status=row.status;
      line.append(make('strong',labels[row.status]+' · '+row.resource));
      if(row.status!=='PASS')line.append(make('div',row.detail+' · '+row.code));
      list.append(line);
    }
    const out=report.apiOutput;
    result.append(list,make('p','成员返回策略 · '+out.mode+'　模型思考 '+out.reasoning+
      '　执行过程 '+out.steps+'　回答 '+out.answer),
      make('small','生效仍以提交时的账号、版本、文档可见性、配额及路由为准。可选工具会按本轮授权过滤。'));
  });
  await load();
}
