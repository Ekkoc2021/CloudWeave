'use strict';

const mcpBase = '/admin/mcp';
const skillBase = '/admin/skills';
const approvalLabels = {PENDING:'待审核', APPROVED:'已批准', REJECTED:'已驳回', REVOKED:'已注销'};
let registrations = [], skillRows = [], skillTools = [], activeSkill;
let selectedRemote, discoveryOffset = 0, discoveryVersion = 0;

function capabilityTab(skills) {
  el('mcpPanel').hidden = skills;
  el('skillsPanel').hidden = !skills;
  el('mcpTab').classList.toggle('selected', !skills);
  el('skillsTab').classList.toggle('selected', skills);
}
listen(el('mcpTab'),'click',()=>capabilityTab(false));
listen(el('skillsTab'),'click',()=>capabilityTab(true));
async function loadCapabilities() {
  const [servers, all, log, versions, tools] = await Promise.all([
    api(mcpBase+'/servers'), api(mcpBase+'/registrations'), api(mcpBase+'/reviews'),
    api(skillBase), api('/admin/tools')
  ]);
  registrations = all;
  await enterpriseTools.load();
  skillRows = versions;
  skillTools = tools;
  optionList('serverAlias', servers.map(name=>[name,name]));
  el('discover').disabled = !servers.length;
  resetDiscovery();
  drawRegistrations();
  el('reviewHistory').replaceChildren(...log.map(item=>make('p',
    [dateLabel(item.decidedAt), item.alias, item.decidedBy, approvalLabels[item.status], item.reason].join(' · '))));
  el('skillList').replaceChildren(...versions.filter(s=>s.head===s.revision).map(s=>
    action(refOf(s)+(s.enabled?'':' · 已注销'),()=>selectSkill(s))));
  selectSkill();
}
function resetDiscovery() {
  discoveryVersion++;
  selectedRemote = null;
  discoveryOffset = 0;
  el('foundTools').replaceChildren();
  el('prevTools').disabled = el('nextTools').disabled = true;
  text('discoveryNote',value('serverAlias')?'仅展示只读契约。多参数工具需由部署端指定授权对象字段。':'本项目尚未配置受信 MCP 连接。');
  text('proposalTitle','先从发现结果中选择工具');
}
listen(el('serverAlias'),'change', resetDiscovery);
listen(el('discoveryQuery'),'input', resetDiscovery);
async function discoverTools(offset) {
  const id = ++discoveryVersion;
  const server = value('serverAlias');
  const query = new URLSearchParams({q:value('discoveryQuery'),offset,limit:5});
  const page = await api(mcpBase+'/servers/'+server+'/tools?'+query);
  if (id!==discoveryVersion) return;
  discoveryOffset = offset;
  el('foundTools').replaceChildren();
  for (const item of page.items) {
    const row = make('div','','row');
    const alias = server+'_'+item.remote;
    row.append(make('span',item.remote+' · '+item.parameter),make('small',item.description));
    if(item.schema)row.append(enterpriseTools.details(item.schema));
    if (registrations.some(r=>r.alias===alias)) row.append(make('small','已登记'));
    else row.append(action('选择',()=>{
      selectedRemote = {server, remote:item.remote};
      text('proposalTitle',alias+' · 参数 '+item.parameter);
    }));
    el('foundTools').append(row);
  }
  text('discoveryNote',page.total ? '共 '+page.total+' 项 · 第 '+(offset/5+1)+' 页' : '没有匹配的工具');
  el('prevTools').disabled = offset===0;
  el('nextTools').disabled = offset+5>=page.total;
}
listen(el('discoveryForm'),'submit',()=>discoverTools(0));
// Pagination owns the disabled state. Older responses are discarded using discoveryVersion.
for (const [id,delta] of [['prevTools',-5],['nextTools',5]]) {
  el(id).addEventListener('click',()=>discoverTools(discoveryOffset+delta).catch(err=>notify(err.message)));
}
listen(el('proposal'),'submit',async ()=>{
  if (!selectedRemote) throw Error('请先选择远程工具');
  await api(mcpBase+'/registrations','POST',{...selectedRemote,purpose:value('toolPurpose'),exclusion:value('toolExclusion'),
    example:value('toolExample'),maxChars:Number(value('outputLimit')),reconnect:el('reconnect').checked});
  el('proposal').reset();
  await loadCapabilities();
  notify('已提交，审批通过前应用不可用此工具');
});
listen(el('registrationQuery'),'input',drawRegistrations);
function registrationCard(row,reload) {
  const p = row.config;
  const label = approvalLabels[row.status];
  const card = make('div','','review-item');
  if(row.contract)card.append(enterpriseTools.details(row.contract.http||row.contract.cwJoint?row.contract:row.contract.inputSchema));
  card.append(make('strong',row.alias+' · '+label+' · '+row.submittedBy),
    make('p',p.purpose+'。不适用于'+p.exclusion+'。'),
    make('small',p.server+' → '+p.remote+' · '+row.parameter+' = '+p.example+' · 上限 '+p.maxChars+' 字 · '+
      (p.reconnect?'调用前可重连一次':'不重连')));
  if (me.role==='OWNER' && ['PENDING','APPROVED'].includes(row.status)) {
    const reason = make('input');
    reason.maxLength = 300;
    reason.placeholder = '审核或注销理由';
    reason.setAttribute('aria-label',row.alias+' 审批意见');
    const controls = make('div','','actions');
    const decide = (caption,status)=>action(caption,async ()=>{
      if (!reason.value.trim()) throw Error('请填写理由');
      if (!confirm('确认'+caption+' '+row.alias+'？')) return;
      await api(mcpBase+'/registrations/'+row.alias+'/decision','POST',{status,reason:reason.value.trim()});
      await reload();
      notify('状态已更新');
    });
    if (row.status==='PENDING') {
      if (me.user!==row.submittedBy) controls.append(decide('批准','APPROVED'));
      controls.append(decide('驳回','REJECTED'));
    } else controls.append(decide('永久注销','REVOKED'));
    card.append(reason,controls);
  }
  if (row.status==='PENDING' && me.user===row.submittedBy)
    card.append(make('small','你是提交人，请由另一位项目所有者批准。'));
  return card;
}
function drawRegistrations() {
  const list = el('registrations');
  list.replaceChildren();
  for (const row of registrations) {
    const p = row.config;
    const label = approvalLabels[row.status];
    if (![row.alias,p.purpose,label].join(' ').toLowerCase().includes(value('registrationQuery').toLowerCase())) continue;
    list.append(registrationCard(row,loadCapabilities));
  }
  if (!list.children.length) list.append(make('small','暂无匹配的登记记录'));
}

function selectSkill(row) {
  activeSkill = row;
  el('skillForm').reset();
  el('skillKey').readOnly = !!row;
  el('exportSkill').hidden = el('retireSkill').hidden = !row?.enabled;
  el('publishSkill').hidden = !!row && !row.enabled;
  el('skillKey').value = row?.key || '';
  text('skillStatus',row ? refOf(row)+(row.enabled?' · 下次发布为 v'+(row.head+1):' · 已注销') : '新增 Skill');
  fillSkill(row?.config);
  const versions = el('skillVersions');
  versions.replaceChildren();
  if (!row) return;
  const previous = skillRows.find(s=>s.key===row.key && s.revision===row.revision-1);
  if (previous) {
    const labels = {name:'名称',summary:'摘要',instructions:'操作步骤',agents:'应用范围',tools:'工具范围',loading:'加载方式',search:'搜索开关'};
    const changed = Object.keys(labels).filter(field=>JSON.stringify(row.config[field])!==JSON.stringify(previous.config[field]));
    const diff = make('details');
    diff.append(make('summary','对比 v'+previous.revision+' · '+(changed.length ? changed.map(k=>labels[k]).join('、') : '内容相同')));
    for (const field of changed) {
      diff.append(make('strong',labels[field]),make('p','原值 · '+JSON.stringify(previous.config[field])),
        make('p','现值 · '+JSON.stringify(row.config[field])));
    }
    versions.append(diff);
  }
  for (const item of skillRows.filter(s=>s.key===row.key)) {
    const line=make('div','','row');
    line.append(make('span',refOf(item)+' · '+item.createdBy+' · '+dateLabel(item.createdAt)),action('查看',()=>selectSkill(item)));
    versions.append(line);
  }
}
function fillSkill(config) {
  if (config) {
    el('skillName').value = config.name;
    el('skillSummary').value = config.summary;
    el('skillBody').value = config.instructions;
    el('skillAgents').value = config.agents.join(', ');
    el('skillLoading').value = config.loading;
    el('skillSearch').checked = config.search;
  }
  const choices = el('skillTools');
  choices.replaceChildren();
  for (const name of new Set([...skillTools,...(config?.tools || [])])) {
    const box = make('input');
    box.type='checkbox';
    box.value=name;
    box.checked=!!config?.tools.includes(name);
    const label=make('label',name+(skillTools.includes(name)?'':' · 已移除'));
    label.prepend(box);
    choices.append(label);
  }
}
listen(el('newSkill'),'click',()=>selectSkill());
listen(el('skillForm'),'submit',async ()=>{
  const id=key('skillKey');
  const config={name:value('skillName'), summary:value('skillSummary'), instructions:value('skillBody'),
    agents:parts('skillAgents'),loading:value('skillLoading'),search:el('skillSearch').checked,
    tools:Array.from(el('skillTools').querySelectorAll(':checked'),n=>n.value)};
  const saved=await api(skillBase+'/'+id,'PUT',{expectedRevision:activeSkill?.head||0,enabled:true,config});
  await loadCapabilities();
  selectSkill(saved);
  notify('已发布 '+refOf(saved)+'，已有应用继续使用原版本');
});
listen(el('retireSkill'),'click',async ()=>{
  if (!confirm('注销后该标识不可恢复，所有引用此技能的版本都将停用。确定继续？')) return;
  await api(skillBase+'/'+activeSkill.key+'/retire','POST',{expectedRevision:activeSkill.head});
  await loadCapabilities();
  notify('技能已注销');
});
listen(el('exportSkill'),'click',async ()=>{
  const ref=refOf(activeSkill);
  const content=await api(skillBase+'/'+ref+'/export');
  const link=make('a');
  link.href=URL.createObjectURL(new Blob([JSON.stringify(content,null,2)],{type:'application/json'}));
  link.download=ref+'.json';
  link.click();
  setTimeout(()=>URL.revokeObjectURL(link.href),1000);
});
listen(el('skillFile'),'change',async ()=>{
  const file=el('skillFile').files[0];
  el('skillFile').value='';
  if (!file) return;
  if (file.size>65536) throw Error('技能包不能超过 64 KiB');
  let content;
  try { content=JSON.parse(await file.text()); } catch { throw Error('请导入有效 JSON 文件'); }
  const config=await api(skillBase+'/import','POST',content);
  selectSkill();
  fillSkill(config);
  notify('已校验并填入预览，请人工审查后再发布');
});
