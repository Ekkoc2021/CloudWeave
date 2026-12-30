'use strict';

// One disposable view per Agent and operation. Stale responses must never replace
// a newer selection, or be submitted under another project's credentials.
const qualityCenter = (() => {
  const select = el('qualityAgent');
  const actions = {access:qualityAccess, gate:qualityRegression, api:qualityApi};
  let visit, serial=0, selected='', tab, dispose;

  function leave() {
    ++serial;
    dispose?.();
    dispose = undefined;
    el('qualityContent').replaceChildren();
  }
  function status(message) {
    const note=make('p',message,'qaPanel');
    note.setAttribute('role','status');
    el('qualityContent').replaceChildren(note);
  }
  async function render(reload=false, preferred) {
    leave();
    const current=serial;
    const active=()=>current===serial && visit===navigation && !el('quality').hidden;
    const owner=me.role==='OWNER' && me.channel!=='DELEGATED';
    if (!owner) tab='api';
    for (const item of el('quality').querySelectorAll('[data-quality]')) {
      item.hidden=!owner && item.dataset.quality!=='api';
      item.setAttribute('aria-pressed',String(tab===item.dataset.quality));
    }
    el('qualityEdit').disabled=true;
    text('qualityProject',me.project);
    text('qualityRevision','—');
    text('qualityLive','—');
    status('正在读取项目配置…');
    try {
      if(reload) {
        select.disabled=true;
        const drafts=await api('/admin/agents');
        if(!active())return;
        select.replaceChildren(...drafts.map(d=>new Option(d.name+' · '+d.agentKey,d.agentKey)));
        select.disabled=!drafts.length;
        const desired=preferred||selected;
        if(drafts.some(d=>d.agentKey===desired))select.value=desired;
        else if(preferred)throw Error('该 Agent 已不可用，请刷新列表。');
      }
      selected=select.value;
      if(!selected) {
        status('还没有草稿，请先在工作台创建并保存一个 Agent。');
        el('qualityContent').firstChild.append(action('创建 Agent',()=>edit(),'primary'));
        return;
      }
      const draft=await api('/admin/agents/'+selected);
      if(!active())return;
      text('qualityRevision','v'+draft.revision+' · '+draft.spec.mode);
      text('qualityLive',draft.activeId ? draft.activeId.slice(0,8)+' · 部署 '+draft.deploymentVersion : '尚未发布');
      el('qualityLive').title=draft.activeId||'';
      el('qualityEdit').disabled=false;
      const root=make('div');
      el('qualityContent').replaceChildren(root);
      if(tab==='api'&&!draft.activeId){
        status('当前 Agent 还未发布。先预演权限和验证草稿，发布后可发起真实请求。');
        return;
      }
      const cleanup=await actions[tab](root,selected,draft,active);
      if(typeof cleanup==='function') {
        if(active())dispose=cleanup;else cleanup();
      }
    } catch(error) {
      if(active())status(error.message);
    }
  }
  select.addEventListener('change',()=>render());
  for(const item of el('quality').querySelectorAll('[data-quality]')){
    listen(item,'click',()=>{
      if(tab===item.dataset.quality)return;
      tab=item.dataset.quality;
      return render(select.disabled);
    });
  }
  listen(el('qualityRefresh'),'click',()=>render(true));
  listen(el('qualityEdit'),'click',()=>edit(selected));
  listen(el('qualityFromDraft'),'click',()=>go('quality',{key:value('key'),tab:'gate'}));
  listen(el('qualityFromContract'),'click',()=>{
    el('integration').close();
    return go('quality',{key:el('qualityFromContract').dataset.key,tab:'api'});
  });
  return {
    leave,
    open(seq,target) {
      visit=seq;
      tab=target?.tab||'access';
      return render(true,target?.key);
    },
    async blocked(error,key,seq) {
      if(!['REGRESSION_PENDING','REGRESSION_REQUIRED','REGRESSION_FAILED'].includes(error.code)
        ||me.role!=='OWNER'||seq!==navigation)return false;
      await go('quality',{key,tab:'gate'});
      notify(error.message);
      return true;
    }
  };
})();
