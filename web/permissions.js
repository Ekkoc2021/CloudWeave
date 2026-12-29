'use strict';

const memberApi = '/admin/access/members';
const grantsApi = '/v1/delegations';
const parts = id => value(id).split(/[，,\s]+/).filter(Boolean);
const dateLabel = iso => new Date(iso).toLocaleString('zh-CN', {hour12: false});
const roles = {ADMIN:'项目管理员', DEVELOPER:'开发者', VIEWER:'使用者', OWNER:'项目所有者'};
const auditActions = {'access.saved':'保存授权','access.disabled':'停用成员','access.rotated':'签发密钥',
  'access.delegated':'签发委托','access.recalled':'撤销委托'};
let members = [], selectedMember, currentDraft, clearTimer;

function clearIssued() {
  clearTimeout(clearTimer);
  el('issued').value = '';
  el('issuedBox').hidden = true;
}
function reveal(result) {
  if (el('permissions').hidden) return;
  el('issued').value = result.token;
  text('expires', '有效至 ' + dateLabel(result.expiresAt) + '，此处将在 60 秒后清除。');
  el('issuedBox').hidden = false;
  el('issuedBox').scrollIntoView({block:'center'});
  clearTimer = setTimeout(clearIssued, 60000);
}
listen(el('forgetSecret'), 'click', clearIssued);
window.addEventListener('pagehide', clearIssued);

function memberOptions() {
  const enterprise = value('channel') === 'ENTERPRISE';
  el('externalIdentity').hidden = !enterprise;
  el('clientId').required = el('subject').required = enterprise;
  const admin = value('memberRole') === 'ADMIN';
  el('delegable').disabled = admin;
  if (admin) el('delegable').checked = false;
  el('grantApps').disabled = el('grantDocs').disabled = admin;
  text('roleNote', admin ? '可管理本项目应用、模型、策略和全部文档。工具对象仍需授权。成员管理仅限所有者。' :
    value('memberRole') === 'DEVELOPER' ? '可调用授权应用并修改其草稿，无发布权。' : '可调用授权应用和读取指定文档。');
  el('rotation').hidden = !selectedMember || !selectedMember.profile.enabled ||
    selectedMember.profile.channel !== 'KEY' || enterprise;
  el('revokeMember').hidden = !selectedMember?.profile.enabled;
}
for (const id of ['memberRole','channel']) listen(el(id),'change',memberOptions);
function selectMember(row) {
  clearIssued();
  selectedMember = row;
  el('memberForm').reset();
  const p = row?.profile;
  el('memberKey').readOnly = !!row;
  text('memberTitle', row ? row.member + ' · v' + row.version : '新增成员');
  if (p) {
    const fields = {memberKey:row.member, memberRole:p.role, channel:p.channel, clientId:p.clientId,
      subject:p.subject, concurrency:p.maxInFlight, grantApps:p.rights.agents.join(', '),
      grantDocs:p.rights.documents.join(', '), grantObjects:p.rights.objects.join(', ')};
    for (const [id, v] of Object.entries(fields)) el(id).value = v ?? '';
    el('enabled').checked = p.enabled;
    el('delegable').checked = p.delegable;
    text('validity',row.validUntil ? '到期 ' + dateLabel(row.validUntil) : '未签发密钥');
  }
  memberOptions();
}
function memberList() {
  const list = el('memberList');
  list.replaceChildren();
  for (const m of members.filter(m => m.member.includes(value('memberFilter')))) {
    list.append(action(m.member + ' · ' + (m.profile.enabled ? roles[m.profile.role] : '停用'), () => selectMember(m)));
  }
}
listen(el('memberFilter'),'input',memberList);
listen(el('newMember'),'click',() => selectMember());

function choices(id, title, options) {
  const group = el(id);
  group.replaceChildren(make('strong', title));
  for (const name of options) {
    const item = make('label');
    const box = make('input');
    box.type = 'checkbox';
    box.value = name;
    item.append(box, name);
    group.append(item);
  }
}
async function loadPermissions(focus) {
  clearIssued();
  text('accessScope',me.project + ' / ' + me.user + ' / ' + roles[me.role]);
  const owner = me.role === 'OWNER';
  el('ownerPanel').hidden = el('accessHistory').hidden = !owner;
  el('delegateForm').hidden = !me.delegable;
  if (owner) {
    const [rows, log] = await Promise.all([api(memberApi),api('/admin/access/audit')]);
    members = rows;
    memberList();
    selectMember(rows.find(m=>m.member === focus));
    el('accessAudit').replaceChildren(...log.map(e=>make('p',
      [dateLabel(e.at),e.actor,auditActions[e.action] || e.action,e.target].join(' · '))));
  }
  if (me.delegable) {
    const r = await api('/v1/access');
    el('delegateApp').replaceChildren(...r.agents.map(k => new Option(k,k)));
    choices('delegateDocs','文档',r.documents);
    choices('delegateObjects','工具对象',r.objects);
  }
  const grants = await api(grantsApi);
  const list = el('grantList');
  list.replaceChildren();
  if (!grants.length) list.append(make('p','暂无委托记录'));
  for (const g of grants) {
    const row = make('div','','row');
    row.append(make('span',[g.member, ...g.rights.agents, ...g.rights.documents, ...g.rights.objects,
      g.taskRelease?(g.boundRun?'已绑定 '+g.boundRun:'单任务待使用'):'限时多次',dateLabel(g.expiresAt),g.active?'有效':'已失效'].join(' · ')));
    if (g.active) row.append(action('撤销',async () => {
      await api(grantsApi+'/'+g.id+'/revoke','POST');
      await loadPermissions(selectedMember?.member);
    }));
    list.append(row);
  }
}
listen(el('memberForm'),'submit',async () => {
  const id = key('memberKey');
  const profile = {role:value('memberRole'), channel:value('channel'), enabled:el('enabled').checked,
    maxInFlight:Number(value('concurrency')), delegable:el('delegable').checked,
    rights:{agents:parts('grantApps'), documents:parts('grantDocs'), objects:parts('grantObjects')}};
  if (profile.role === 'ADMIN') profile.rights.agents = profile.rights.documents = [];
  if (profile.channel === 'ENTERPRISE') Object.assign(profile,{clientId:value('clientId'),subject:value('subject')});
  if (selectedMember && !confirm('保存将使旧密钥、委托与会话失效，确认保存？')) return;
  await api(memberApi+'/'+id,'PUT',{expectedVersion:selectedMember?.version || 0, profile});
  await loadPermissions(id);
  notify('授权已保存');
});
listen(el('revokeMember'),'click',async () => {
  const {member,version} = selectedMember;
  if (!confirm('立即停用 '+member+' 及其委托？')) return;
  await api(memberApi+'/'+member+'/revoke','POST',{expectedVersion:version});
  await loadPermissions(member);
});
listen(el('rotate'),'click',async () => {
  const {member,version} = selectedMember;
  if (!el('keyDays').reportValidity() || !confirm('为已保存的 '+member+' 授权签发新密钥？旧密钥和委托立即失效。')) return;
  const result = await api(memberApi+'/'+member+'/rotate','POST',{expectedVersion:version,days:Number(value('keyDays'))});
  try { await loadPermissions(member); } finally { reveal(result); }
});
listen(el('delegateForm'),'submit',async () => {
  const selected = id => Array.from(el(id).querySelectorAll(':checked'),n=>n.value);
  const rights = {agents:[value('delegateApp')], documents:selected('delegateDocs'), objects:selected('delegateObjects')};
  const result = await api(grantsApi,'POST',{seconds:Number(value('seconds')),singleRun:el('singleRun').checked, rights});
  try { await loadPermissions(); } finally { reveal(result); }
});

async function openDraft(id) {
  const visit = ++navigation;
  const draft = await api('/admin/agents/'+id);
  if (visit !== navigation) return;
  currentDraft = {id, ...draft};
  el('devArgs').value='';
  text('devResult','');
  text('devTitle',draft.spec.name+' · v'+draft.revision);
  el('devInstructions').value = draft.spec.instructions;
  show('devDraft');
}
listen(el('devPreview'),'click',async()=>{
  const {id,spec}=currentDraft;
  const visit=navigation;
  text('devResult','正在校验…');
  try{
    const inputs=JSON.parse(value('devArgs')||'{}');
    await api('/admin/agents/'+id+'/preflight','POST',{
      spec:{...spec,instructions:value('devInstructions')},sample:{message:value('devMessage'),inputs}});
    if(visit===navigation)text('devResult','结构与样例通过，模型、授权和资源在管理员发布时检查。');
  }catch(err){
    if(visit===navigation)text('devResult',err instanceof SyntaxError?'请填写有效的 JSON 对象':err.message);
  }
});
listen(el('devForm'),'submit',async () => {
  const {id,spec,revision} = currentDraft;
  await api('/admin/agents/'+id,'PUT',{expectedRevision:revision,spec:{...spec,instructions:value('devInstructions')}});
  await go('home');
  notify('已更新草稿，等待管理员发布');
});
