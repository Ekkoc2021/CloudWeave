// Installed only for the web edition. Source and evidence paths stay local to a checkout.
(()=>{
  'use strict';
  const hosted = new Set([
    "/learn/learn.html",
    "/learn/architecture-lab.html",
    "/learn/cluster.html",
    "/learn/cluster-topology.html",
    "/learn/outcomes.html",
    "/learn/interview.html",
    "/learn/trace-lab.html",
    "/learn/identity-lab.html",
    "/learn/identity-workspaces.html",
    "/learn/identity-federation.html",
    "/learn/guide.html",
    "/learn/telecom-preview.html",
    "/learn/telecom-identity.html",
    "/learn/operations-lab.html",
    "/learn/quality-center.html",
    "/learn/telecom-cases.html",
    "/learn/evaluation-start.html",
    "/learn/agent-api-delivery.html",
    "/learn/billing-tail.html",
    "/learn/evaluation-scenarios.html"
  ]);
  const dialog = document.createElement('dialog');
  dialog.setAttribute('aria-label','在项目中查阅');
  dialog.style.cssText='max-width:min(460px,85vw);box-sizing:border-box;border:1px solid #dde4ef;border-radius:16px;padding:24px;color:#193457;overflow-wrap:anywhere;background:white';
  const message = document.createElement('p'),path = document.createElement('code');
  message.textContent='此文件随项目提供。请从仓库根目录打开以下路径，或在本地查阅完整离线手册。';
  const close = document.createElement('button');
  close.type='button';
  close.textContent='知道了';
  close.onclick=()=>dialog.close();
  dialog.append(message,path,document.createElement('hr'),close);
  document.body.append(dialog);
  function update(link){
    const raw=link.getAttribute('href');
    if(!raw || raw.startsWith('#'))return;
    if(raw==='http://127.0.0.1:8186/' || raw==='http://127.0.0.1:58900/'){link.href='/';return;}
    const url=new URL(raw,location.href);
    if(url.origin!==location.origin || url.pathname==='/' || hosted.has(url.pathname))return;
    if(!/^https?:$/.test(url.protocol))return;
    const file=url.pathname.startsWith('/learn/')?'docs/'+url.pathname.slice(7):url.pathname.slice(1);
    link.title='在项目中查阅 '+file;
    link.setAttribute('href','#offline-source');
    link.removeAttribute('target');
    link.addEventListener('click',event=>{
      event.preventDefault();
      path.textContent=file;
      if(!dialog.open)dialog.showModal();
    });
  }
  for(const link of document.links)update(link);
  new MutationObserver(records=>{
    for(const r of records)for(const node of r.addedNodes) {
      if(node.nodeType!==1)continue;
      if(node.matches('a[href]'))update(node);
      for(const link of node.querySelectorAll('a[href]'))update(link);
    }
  }).observe(document.body,{childList:true,subtree:true});
})();