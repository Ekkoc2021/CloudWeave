'use strict';

// Account and tenant screens stay independent of the existing project bearer login.
(() => {
  const q=id=>document.getElementById(id);
  const entry=q('entry');
  if(!entry)return;
  const E=(tag,style,...children)=>{
    const node=document.createElement(tag);
    if(style)node.className=style;
    node.append(...children.filter(v=>v!==null&&v!==undefined&&v!==false));
    return node;
  };
  const box=(cls,...parts)=>E('div',cls,...parts);
  const title=(level,text)=>E('h'+level,'',text);
  const note=text=>E('p','id-note',text);
  const badge=(label,kind='')=>E('span','id-pill '+kind,label);
  const line=(...parts)=>box('id-line',...parts);
  const actions=(...parts)=>box('id-actions',...parts);
  const symbol=(name,label)=>line(glyph(name),label);
  const compact=value=>String(value||'').trim();
  const date=value=>{
    const at=new Date(value);
    return !value||isNaN(at.getTime())?'—':at.toLocaleString('zh-CN',{hour12:false});
  };
  const alertBox=()=>{
    const node=box('id-error');
    node.setAttribute('role','alert');
    return node;
  };
  function describe(error){
    return error instanceof TypeError?'无法连接服务，请检查网络后再试。':error.message||'操作未完成，请重试。';
  }
  function button(label,run,style='',icon=''){
    const btn=E('button',style,icon?glyph(icon):null,label);
    btn.type=run?'button':'submit';
    if(run)btn.addEventListener('click',async()=>{
      if(btn.disabled)return;
      btn.disabled=true;
      try{await run(btn);}
      catch(e){notify(describe(e));}
      finally{btn.disabled=false;}
    });
    return btn;
  }
  const primary=(label,fn,icon)=>button(label,fn,'primary',icon);
  function field(name,caption,options={}){
    const {value='',hint,items,rows,optional=false,wide=false,...props}=options;
    const node=E(items?'select':rows?'textarea':'input');
    if(items){
      for(const [key,label] of items)node.add(new Option(label,key));
    }else if(rows)node.rows=rows;
    else node.autocomplete='off';
    Object.assign(node,{name,required:!optional},props);
    if(!items||value!=='')node.value=value??'';
    if(node.type==='password')node.spellcheck=false;
    return E('label',wide?'id-wide':'',caption,node,hint?E('small','',hint):null);
  }
  function check(name,label,checked){
    const node=E('input');
    Object.assign(node,{type:'checkbox',checked:!!checked,name});
    return E('label','id-check',node,label);
  }
  const values=form=>Object.fromEntries(new FormData(form));
  function handle(form,problem,run){
    form.addEventListener('submit',async event=>{
      event.preventDefault();
      if(form.getAttribute('aria-busy')==='true')return;
      problem.textContent='';
      const data=values(form);
      const submit=event.submitter;
      if(submit)submit.disabled=true;
      form.setAttribute('aria-busy','true');
      try{await run(data,form);}
      catch(e){
        problem.textContent=describe(e);
        if(e.status===409&&form.closest('dialog')&&snapshot){
          const reload=button('关闭并刷新列表',async()=>{
            await refresh();
          });
          reload.id='idConflictRefresh';
          problem.append(note('本次变更未保存。请核对最新记录再操作，刷新将丢弃本次输入。'),reload);
        }
        problem.scrollIntoView({block:'nearest'});
      }finally{
        if(submit)submit.disabled=false;
        form.removeAttribute('aria-busy');
      }
    });
    return form;
  }

  // Original local artwork. Fixed coordinates only, no server text enters SVG markup.
  function threads(){
    function draw(tag,attrs){
      const n=document.createElementNS('http://www.w3.org/2000/svg',tag);
      for(const [a,v] of Object.entries(attrs))n.setAttribute(a,v);
      return n;
    }
    const art=draw('svg',{viewBox:'0 0 560 250','aria-hidden':'true',preserveAspectRatio:'none'});
    for(let i=0;i<31;i++){
      const u=i/30;
      const path='M -10 '+(86+u*89)+' C 184 '+(-62+u*108)+' 276 '+(310-u*210)+' 570 '+(54+u*99);
      art.append(draw('path',{d:path,stroke:i<14?'#95caff':'#bcabff',opacity:.66-u*.35,fill:'none','stroke-width':1.12}));
    }
    for(const [cx,cy] of [[90,74],[235,110],[405,139],[484,107]]){
      art.append(draw('circle',{cx,cy,r:14,fill:'#8ebdff',opacity:.24}),
          draw('circle',{cx,cy,r:5,fill:'#dbefff',stroke:'white'}));
    }
    return art;
  }
  function buildEntry(){
    entry.classList.add('id-entry');
    const intro=entry.querySelector('.intro');
    intro.replaceChildren(
      E('span','id-overline','CLOUDWEAVE  /  ENTERPRISE'),
      E('h1','', '从一个账号，',E('br'),'进入团队的工作空间。'),
      note('在团队中配置业务助手，管理工具审批与交付质量。'),
      threads(),
      box('id-intro-foot',symbol('permissions','项目授权'),symbol('reviews','独立审批'),symbol('kb','学习实训'))
    );
    const auth=box('id-access');
    const card=box('id-signin',auth);
    const legacy=q('login');
    legacy.querySelector('h2').textContent='使用项目令牌';
    legacy.querySelector('small').textContent='仅填写项目访问令牌或企业令牌。请勿填写模型 API Key。';
    legacy.querySelector('button').textContent='进入项目';
    legacy.querySelector('input').placeholder='项目令牌或企业令牌';
    card.append(legacy);
    entry.append(card);
    return auth;
  }
  const access=buildEntry();
  const portal=box('id-portal');
  portal.id='idPortal';
  portal.hidden=true;
  document.body.append(portal);

  // Console session, project credential and legacy bearer have separate lifetimes.
  // Never put any of them in browser storage, hrefs, FormData logs or the DOM.
  let status,session,snapshot,active='projects',refreshId=0,expiryId;
  const clean=value=>compact(value)||null;

  async function request(path,body,publicCall=false){
    const owner=session;
    const headers={Accept:'application/json'};
    if(!publicCall){
      if(!owner)throw Error('请先登录。');
      headers.Authorization='Bearer '+owner.token;
    }
    if(body!==undefined)headers['Content-Type']='application/json';
    const response=await fetch('/identity'+path,{method:body===undefined?'GET':'POST',
      cache:'no-store',redirect:'error',credentials:'omit',headers,body:JSON.stringify(body)});
    const data=await response.json().catch(()=>({}));
    if(!publicCall&&session!==owner)throw Error('当前会话已变更。');
    if(!response.ok){
      if(response.status===401&&!publicCall&&(path==='/overview'||data.code==='SESSION_EXPIRED'))leave('会话已失效，请重新登录。');
      const problem=data.code==='MFA_REQUIRED'?'该账号需要验证器动态码，请重新输入当前 6 位数字。':
        response.status===429?'请求过于频繁，请稍后再试。':data.message||'操作未完成，请核对输入后重试。';
      throw Object.assign(Error(problem),{code:data.code,status:response.status});
    }
    return data;
  }
  const localPassword=(name,caption)=>field(name,caption,{type:'password',
    autocomplete:'new-password',maxLength:72,hint:'至少 12 个字符，最多 72 字节。'});
  const currentPassword=(name='currentPassword')=>field(name,'当前密码',{type:'password',autocomplete:'current-password'});
  const otp=(optional=false)=>field('otp',optional?'动态码（已启用时填写）':'验证器动态码',{
    type:'text',inputMode:'numeric',autocomplete:'one-time-code',maxLength:6,pattern:'[0-9]{6}',optional,placeholder:'6 位数字'
  });
  function passwordPair(data){
    if(data.password!==data.confirm)throw Error('两次密码不一致，请重新核对。');
    const n=new TextEncoder().encode(data.password).length;
    if(Array.from(data.password.trim()).length<12||n>72)throw Error('密码至少 12 个字符，最多 72 字节。');
    return data.password;
  }
  const confirmation=()=>field('confirm','再次输入新密码',{type:'password',autocomplete:'new-password',maxLength:72});
  const accountName=(name='username',value='',locked=false)=>field(name,'账号标识',{value,
    pattern:'[a-z][a-z0-9._\\-]{2,47}',maxLength:48,readOnly:locked,autocomplete:'username',spellcheck:false,
    placeholder:'例 lin.zhou',hint:locked?null:'3 至 48 位，以小写字母开头，可含数字、点、横线和下划线。'});
  const displayName=(value='')=>field('displayName','姓名或显示名',{value,maxLength:128,placeholder:'例 周林'});
  const usernameField=(value,ldap)=>field('username',ldap?'企业目录账号':'账号',{value,maxLength:128,
    autocomplete:'username',spellcheck:false,placeholder:ldap?'输入 LDAP 账号':'输入登录账号'});
  async function startSession(result){
    if(result.unboundSubject){
      const ref=E('code','id-ref',result.unboundSubject);
      access.replaceChildren(title(2,'企业身份尚未关联'),note('请联系平台管理员关联外部主体标识，再使用企业登录。'),ref,
        button('返回登录',()=>login()));
      return;
    }
    if(!result.token)throw Error('未取得有效会话。');
    if(entry.hidden)throw Error('已进入其他项目，请在新窗口登录。');
    session=result;
    const ttl=Date.parse(session.expiresAt)-Date.now();
    if(Number.isFinite(ttl)&&ttl<=2147483647){
      expiryId=setTimeout(()=>leave('会话到期，请重新登录。'),Math.max(0,ttl));
    }
    access.replaceChildren();
    q('token').value='';
    portal.hidden=false;
    document.body.classList.add('id-inside');
    entry.hidden=true;
    active='projects';
    if(session.mustChangePassword||session.mustEnroll)securityGate();
    else await refresh();
  }
  function leave(message='已退出当前会话。'){
    refreshId++;
    clearTimeout(expiryId);
    session=snapshot=null;
    portal.querySelector('dialog[open]')?.close();
    portal.replaceChildren();
    document.body.classList.remove('id-inside');
    portal.hidden=true;
    entry.hidden=false;
    login('',message);
    window.scrollTo(0,0);
  }
  async function logout(){
    let message;
    try{await request('/logout',{});}
    catch{message='本机已退出。未能确认服务端会话撤销，请在重新登录后核对活动会话。';}
    leave(message);
  }
  function authForm(heading,copy,fields,label,submit,extra=[]){
    const err=alertBox();
    const form=E('form','id-auth-form',...fields,err,primary(label));
    handle(form,err,async data=>{
      q('login').inert=true;
      try{await submit(data);}
      finally{q('login').inert=false;}
    });
    access.replaceChildren(title(2,heading),note(copy),form,...extra);
    return form;
  }
  function setup(){
    authForm('初始化 CloudWeave','仅部署负责人可创建首位超级管理员。请使用部署时配置的初始化凭据。',
      [field('setupToken','初始化凭据',{type:'password',autocomplete:'off'}),
       accountName(),displayName(),localPassword('password','设置密码'),confirmation()],
      '创建超级管理员',async data=>{
        await request('/setup',{setupToken:data.setupToken,username:compact(data.username),
          displayName:compact(data.displayName),password:passwordPair(data)},true);
        // Providers are advertised only after the first administrator exists.
        status=await request('/status',undefined,true).catch(()=>({...status,initialized:true,setupEnabled:false}));
        login(compact(data.username),'初始化完成。请使用刚创建的账号登录。');
      },[button('已有账号，返回登录',()=>login(),'id-link')]);
  }
  function login(value='',tip='',ldap=false){
    const options=[];
    if(status?.ldapEnabled){
      options.push(button(ldap?'改用平台账号':'使用 LDAP 账号',()=>login('','',!ldap),'id-link'));
    }
    if(status?.oidcEnabled)options.push(button('企业单点登录',sso,'','permissions'));
    if(status?.setupEnabled&&!status?.initialized)options.push(button('初始化平台',setup));
    const form=authForm(ldap?'企业目录登录':'登录 CloudWeave',
      tip||'查看授权项目，进入你的团队工作空间。',
      [usernameField(value,ldap),field('password','密码',{type:'password',autocomplete:'current-password',
        placeholder:ldap?'输入企业目录密码':'输入账号密码'}),otp(true)],
      '登录',async data=>{
        try{
          const result=await request(ldap?'/ldap':'/login',{username:compact(data.username),
            password:data.password,otp:clean(data.otp)},true);
          await startSession({...result,external:ldap});
        }catch(e){
          if(e.code==='MFA_REQUIRED')form.elements.otp.focus();
          throw e;
        }
      },options.length?[actions(...options)]:[]);
    form.id='idSignIn';
  }

  // The one-use OIDC correlation value survives only the redirect. No account session is persisted.
  const correlation='cw.identity.oidc';
  async function sso(){
    const bytes=crypto.getRandomValues(new Uint8Array(32));
    const binding=btoa(String.fromCharCode(...bytes)).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'');
    sessionStorage.setItem(correlation,binding);
    const data=await request('/oidc/start',{binding},true);
    const dest=new URL(data.url);
    if(dest.protocol!=='https:'||dest.username||dest.password)throw Error('请检查单点登录地址。');
    location.assign(dest.href);
  }
  function takeCallback(){
    const params=new URLSearchParams(location.search);
    if(!params.has('state')||(!params.has('code')&&!params.has('error')))return null;
    history.replaceState(null,'',location.pathname);
    let binding;
    try{
      binding=sessionStorage.getItem(correlation);
      sessionStorage.removeItem(correlation);
    }catch{ /* Reject a redirect if its transient binding is unavailable. */ }
    if(!binding||params.has('error'))return {};
    return {binding,code:params.get('code'),state:params.get('state')};
  }
  function exchange(callback){
    if(!callback.code)return login('','单点登录未完成，请从当前浏览器重新发起。');
    authForm('完成企业登录','如已绑定验证器，请同时输入当前动态码。',[otp(true)],'确认登录',
      async data=>{
        const result=await request('/oidc/callback',{...callback,otp:clean(data.otp)},true);
        await startSession({...result,external:true});
      },[button('重新发起单点登录',sso,'id-link')]);
  }

  // Only a window we just opened at our own origin can receive the scoped project credential.
  // The separate document isolates editor state, diagrams and caches when switching projects.
  function enter(project){
    const path=location.pathname.startsWith('/apps/')?location.pathname:'/';
    const target=window.open(path+'#workspace','_blank');
    if(!target)throw Error('浏览器阻止打开工作台，请允许本网站的弹出窗口。');
    const owner=session;
    return new Promise((resolve,reject)=>{
      let exchanged=false;
      const stop=err=>{
        clearTimeout(timer);
        window.removeEventListener('message',receive);
        if(err){target.close();reject(err);}
        else resolve();
      };
      const receive=async event=>{
        if(event.origin!==location.origin||event.source!==target)return;
        if(event.data==='cw-project:ready'&&!exchanged){
          exchanged=true;
          try{
            const result=await request('/enter',{project});
            if(owner!==session||target.closed||!result.token)throw Error('项目窗口已失效，请重新进入。');
            target.postMessage({type:'cw-project:credential',token:result.token},location.origin);
          }catch(e){stop(e);}
        }else if(event.data==='cw-project:entered'&&exchanged)stop();
        else if(event.data==='cw-project:denied')stop(Error('无法进入工作台，请刷新权限后重试。'));
      };
      const timer=setTimeout(()=>stop(Error('工作台响应超时，请刷新后重试。')),25000);
      window.addEventListener('message',receive);
    });
  }
  function receiveWorkspace(){
    const source=window.opener;
    if(!source||location.hash!=='#workspace')return false;
    history.replaceState(null,'',location.pathname);
    access.replaceChildren(title(2,'正在进入项目…'),note('请保留原来的身份管理窗口。'));
    q('login').inert=true;
    const receive=async event=>{
      if(event.origin!==location.origin||event.source!==source||
          event.data?.type!=='cw-project:credential'||typeof event.data.token!=='string')return;
      window.removeEventListener('message',receive);
      clearTimeout(timer);
      window.opener=null;
      try{
        await enterWorkspace(event.data.token);
        source.postMessage('cw-project:entered',location.origin);
        const back=button('身份中心',()=>{
          if(!source.closed)source.focus();
          else window.open('/','_blank','noopener');
        },'id-return','permissions');
        q('topline').append(back);
      }catch{
        source.postMessage('cw-project:denied',location.origin);
        q('login').inert=false;
        login('','无法使用本次授权，请重新登录。');
      }
    };
    const timer=setTimeout(()=>{
      window.removeEventListener('message',receive);
      q('login').inert=false;
      login('','项目授权已过期。');
    },25000);
    window.addEventListener('message',receive);
    source.postMessage('cw-project:ready',location.origin);
    return true;
  }

  // Each editor uses an isolated form and carries the revision it was opened with.
  function modal(heading,copy,fields,submitText,save){
    const dialog=E('dialog','id-modal');
    dialog.setAttribute('aria-label',heading);
    const close=()=>dialog.close();
    const issue=alertBox();
    const cancel=button('取消',close);
    const form=E('form','',
      box('id-modal-body',title(2,heading),note(copy),box('id-grid',...fields),issue),
      actions(cancel,primary(submitText))
    );
    handle(form,issue,async(data,form)=>{
      cancel.disabled=true;
      try{
        const message=await save(data,form);
        close();
        if(message)notify(message);
      }finally{cancel.disabled=false;}
    });
    dialog.append(form);
    dialog.addEventListener('cancel',event=>{
      if(form.getAttribute('aria-busy')==='true')event.preventDefault();
    });
    dialog.addEventListener('close',()=>dialog.remove(),{once:true});
    portal.append(dialog);
    dialog.showModal();
    return form;
  }
  function saveAdmin(type,body,success){
    return request('/admin/'+type,body).then(async()=>{
      await refresh();
      return success;
    });
  }
  function confirmAction(heading,description,label,save){
    modal(heading,description,[],label,save);
  }

  const names={OWNER:'项目所有者',ADMIN:'项目管理员',DEVELOPER:'开发者',VIEWER:'使用者',REVIEWER:'工具审批人'};
  const roles=()=>Object.entries(names).filter(([key])=>key!=='REVIEWER');
  const statusPill=enabled=>enabled?badge('已启用','id-ok'):badge('已停用','id-off');
  function roleName(g){
    return g.roleName||names[g.role]||snapshot.workspace.roles.find(r=>r.project===g.project&&r.key===g.role)?.name||g.role;
  }
  const named=(name,key)=>box('id-stack',E('b','',name),E('small','',key));
  const empty=(heading,description)=>box('id-empty',glyph('layers'),title(3,heading),note(description));
  function section(heading,copy,content,...options){
    return box('id-section',box('id-between',box('',title(3,heading),copy?note(copy):null),actions(...options)),content);
  }
  function table(headers,rows,emptyText='暂无记录',copy='更新后可在这里查看。'){
    if(!rows.length)return empty(emptyText,copy);
    const row=cells=>E('tr','',...cells.map((v,i)=>{
      const cell=E('td','',v??'—');
      cell.dataset.label=headers[i];
      return cell;
    }));
    const head=headers.map(text=>{
      const th=E('th','',text);
      th.scope='col';
      return th;
    });
    return box('id-table',E('table','',E('thead','',E('tr','',...head)),E('tbody','',...rows.map(row))));
  }
  function filterList(label,placeholder,rows,keys,render){
    const input=E('input');
    Object.assign(input,{type:'search',placeholder,autocomplete:'off'});
    input.setAttribute('aria-label',placeholder);
    const count=E('span','id-count');
    count.setAttribute('role','status');
    const list=box('id-list');
    const update=()=>{
      const word=compact(input.value).toLowerCase();
      const items=rows.filter(r=>!word||keys(r).filter(Boolean).join(' ').toLowerCase().includes(word));
      count.textContent=items.length+' '+label;
      list.replaceChildren(!items.length&&word?empty('未找到匹配项','请尝试其他关键词。'):render(items));
    };
    input.oninput=update;
    update();
    return box('id-search-group',line(box('id-search',glyph('search'),input),count),list);
  }
  function linkReviewer(project,grant){
    modal('核验原审批身份','项目中有同名成员。请用本人原项目管理员令牌验证一次。审批记录按同一人计算，令牌仍可独立使用，密码账号仅获得审批权限。',
      [field('token','原成员令牌',{type:'password',autocomplete:'off'})],'核验并绑定',async data=>{
        await request('/link-reviewer',{project:project.key,version:grant.version,token:compact(data.token)});
        await refresh();
        return '已绑定，可以进入审批中心。';
      });
  }
  function projectCards(){
    const w=snapshot.workspace;
    const tenantByKey=new Map(w.tenants.map(t=>[t.key,t]));
    const grants=new Map(w.grants.filter(g=>g.username===snapshot.me.username&&g.enabled).map(g=>[g.project,g]));
    const all=w.projects.filter(p=>p.enabled&&tenantByKey.get(p.tenant)?.enabled&&(snapshot.me.superAdmin||grants.has(p.key)));
    const head=box('id-hero',box('id-lead',E('span','id-overline','WORKSPACE'),
      title(2,'欢迎，'+snapshot.me.displayName),
      note('工作台会在独立窗口打开。项目授权由平台管理员分配，变更授权后请重新进入项目。')),
      box('id-figure',threads()));
    const projects=filterList('个项目','搜索项目、标识或租户',all,p=>[p.key,p.name,tenantByKey.get(p.tenant)?.name],items=>
      items.length?box('id-projects',...items.map(project=>{
        const role=snapshot.me.superAdmin?names.OWNER:roleName(grants.get(project.key));
        const grant=snapshot.me.superAdmin?null:grants.get(project.key);
        const btn=grant?.requiresProof?
          primary('核验原审批身份',()=>linkReviewer(project,grant),'arrow'):
          primary('进入项目',()=>enter(project.key),'arrow');
        btn.dataset.project=project.key;
        return box('id-project',box('id-between',box('id-square',glyph('box')),badge(role)),
          title(3,project.name),note(tenantByKey.get(project.tenant)?.name+' · '+project.key),
          grant?.reviewMember?note('审批身份已绑定 · '+grant.reviewMember):null,btn);
      })):empty('还没有可进入的项目',snapshot.me.superAdmin?'到「租户与项目」新建租户和项目。':'请联系平台管理员，为当前账号分配项目角色。'));
    return box('id-flow',head,section('我的项目',null,projects,
      snapshot.me.superAdmin?button('管理项目',()=>change('tenants'),'','edit'):null));
  }

  const entityKey=(value='',label='标识')=>field('key',label,{value,readOnly:!!value,
    maxLength:64,pattern:'[a-z][a-z0-9._\\-]{0,63}',hint:value?'创建后不可修改。':'小写字母开头，支持数字、点、下划线和横线。'});
  const entityName=(value='')=>field('name','名称',{value,maxLength:100});
  const choices=list=>list.map(item=>[item.key,item.name+' · '+item.key]);
  const choose=(items,label='请选择')=>[['',label],...items];
  const linkOptions=(items,value)=>value?items.filter(i=>i[0]===value):choose(items);
  const nullable=(items,label)=>[['',label],...items];
  function organization(kind,row){
    const existing=!!row;
    const heading={tenant:'租户',project:'项目',department:'部门'}[kind];
    const w=snapshot.workspace;
    const fields=[entityKey(row?.key,heading+'标识'),entityName(row?.name)];
    if(kind==='project')fields.push(field('tenant','所属租户',{value:row?.tenant,items:linkOptions(choices(w.tenants),row?.tenant),
      hint:'项目标识全平台唯一，创建后不能跨租户移动。',wide:true}));
    if(kind==='department'){
      fields.push(field('parent','上级部门',{optional:true,value:row?.parent,
        items:nullable(choices(w.departments.filter(d=>d.key!==row?.key)),'无上级部门'),wide:true}));
    }else fields.push(check('enabled','启用'+heading,row?.enabled??true));
    modal((existing?'编辑':'新建')+heading,kind==='department'?'部门用于标记成员归属。项目访问权限需要单独授予。':
      '停用会影响下属项目的访问。请先确认影响范围。',fields,'保存'+heading,data=>{
        const payload={key:data.key,name:compact(data.name),version:row?.version??0};
        if(kind==='department')payload.parent=clean(data.parent);
        else payload.enabled=!!data.enabled;
        if(kind==='project')payload.tenant=data.tenant;
        return saveAdmin(kind,payload,heading+'已保存。');
      });
  }
  function tenants(){
    const {tenants,projects}=snapshot.workspace;
    const tenantSection=section('租户','按生产线管理项目归属。',
      table(['租户','项目数','状态','操作'],tenants.map(t=>[named(t.name,t.key),
        projects.filter(p=>p.tenant===t.key).length,statusPill(t.enabled),button('编辑',()=>organization('tenant',t))]),
      '还没有租户','新建租户后，可以划分不同生产线的项目。'),
      primary('新建租户',()=>organization('tenant'),'plus'));
    const add=primary('新建项目',()=>organization('project'),'plus');
    add.disabled=!tenants.length;
    const projectSection=section('项目','项目是 Agent、知识库与成员授权的隔离边界。',
      filterList('个项目','搜索项目名称、标识或租户',projects,p=>[p.key,p.name,p.tenant],rows=>
        table(['项目','所属租户','状态','操作'],rows.map(p=>[named(p.name,p.key),
          tenants.find(t=>t.key===p.tenant)?.name||p.tenant,statusPill(p.enabled),
          actions(button('编辑',()=>organization('project',p)),button('分配成员',()=>grant(null,{project:p.key})))]),
          '还没有项目',tenants.length?'选择所属租户并创建第一个项目。':'请先新建租户。')),add);
    return box('id-flow',tenantSection,projectSection);
  }

  const departure=offboardingUi({box,named,field,check,modal,button,request,refresh});
  const provider=u=>u.scim?'SCIM · OIDC':u.oidcSubject?'OIDC':u.ldapSubject?'LDAP':'本地密码';
  const memberName=u=>named(u.displayName,u.username);
  const accountOptions=()=>snapshot.accounts.filter(u=>!u.superAdmin&&!u.offboarded).map(u=>[u.username,u.displayName+' · '+u.username]);
  function editAccount(user){
    const idp=user?provider(user):'本地密码';
    const fields=[accountName('username',user?.username,!!user),displayName(user?.displayName),
      field('department','所属部门',{items:nullable(choices(snapshot.workspace.departments),'未分配部门'),
        optional:true,value:user?.department}),
      field('type','登录方式',{items:user?[[idp,idp]]:[['本地密码','账号密码'],['OIDC','企业单点登录'],['LDAP','LDAP 目录']],value:idp})];
    if(!user)fields.push(localPassword('password','初始密码'),confirmation());
    fields.push(field('subject','外部主体标识',{value:user?.oidcSubject||user?.ldapSubject||'',
      maxLength:512,wide:true,readOnly:!!user,hint:user?'已有外部身份无法换绑。请为新主体单独建账号。':'请先在可信身份服务核对主体标识，此关联保存后不能修改。'}),
      check('enabled','允许登录',user?.enabled??true),check('superAdmin','授予超级管理员权限',user?.superAdmin));
    const editor=modal(user?'编辑成员':'新增成员',
      '超级管理员可管理所有成员并进入所有项目。普通成员需要单独分配项目。请使用安全渠道交付初始密码。',fields,'保存成员',
      async data=>{
        const record={username:compact(data.username),displayName:compact(data.displayName),
          enabled:!!data.enabled,superAdmin:!!data.superAdmin,department:clean(data.department),version:user?.version??0,
          oidcSubject:data.type==='OIDC'?compact(data.subject):null,ldapSubject:data.type==='LDAP'?compact(data.subject):null};
        if(!user&&data.type==='本地密码')record.password=passwordPair(data);
        if(record.superAdmin&&!user?.superAdmin&&!confirm('确认授予 '+record.username+' 全平台管理权限？'))throw Error('已取消授权。');
        return saveAdmin('account',record,'成员已保存。');
      });
    const toggle=()=>{
      const elements=editor.elements;
      const external=elements.type.value!=='本地密码';
      for(const key of ['subject','password','confirm','superAdmin']){
        const field=elements[key];
        if(!field)continue;
        const hide=key==='subject'?!external:external;
        field.disabled=field.parentElement.hidden=hide;
        if(hide&&field.type==='password')field.value='';
      }
    };
    editor.elements.type.onchange=toggle;
    toggle();
  }
  function resetAccount(user){
    modal('重置 '+user.username+' 的密码','原会话会失效，使用临时密码登录后需要立即改密。若重置动态码，请先通过独立渠道核对成员身份。',
      [localPassword('password','临时密码'),confirmation(),check('clearMfa','同时清除已绑定的验证器',false)],
      '确认重置',data=>saveAdmin('reset',{username:user.username,version:user.version,
        password:passwordPair(data),clearMfa:!!data.clearMfa},'临时密码已生效。'));
  }
  function toggleAccount(user){
    const verb=user.enabled?'停用':'启用';
    const {username,displayName,department,superAdmin,version,oidcSubject,ldapSubject}=user;
    confirmAction(verb+' '+username,
      user.enabled?'停用后该用户的登录与项目访问会失效。':'重新启用后，用户可按原有授权访问项目。',
      '确认'+verb,()=>saveAdmin('account',{username,displayName,department,superAdmin,version,
        oidcSubject,ldapSubject,enabled:!user.enabled},'账号已'+verb+'。'));
  }
  function memberActions(user){
    if(user.username===snapshot.me.username)return badge('当前账号');
    if(user.offboarded)return badge('权限已回收','id-off');
    return actions(user.scim?null:button('编辑',()=>editAccount(user)),
      !user.superAdmin?button('授权',()=>grant(null,{username:user.username})):null,
      provider(user)==='本地密码'?button('重置密码',()=>resetAccount(user)):
        user.mfaEnabled?button('重置验证器',()=>confirmAction('重置验证器','请先通过独立渠道核对本人身份。重置将撤销此账号的会话。',
          '确认重置',()=>saveAdmin('reset',{username:user.username,version:user.version,clearMfa:true,password:null},'已重置验证器。'))):null,
      button(user.enabled?'停用':'启用',()=>toggleAccount(user),user.enabled?'id-danger':''),
      button('离职回收',()=>departure.preview(user.username),'id-danger'));
  }
  function accounts(){
    const department=key=>snapshot.workspace.departments.find(d=>d.key===key)?.name||'未分配';
    return section('平台成员','临时停用只限制账号登录和工作台访问。离职回收会先展示受影响的权限和已核验的个人密钥，确认后执行。',
      filterList('个账号','搜索成员、部门或登录方式',snapshot.accounts,
        u=>[u.displayName,u.username,department(u.department),provider(u)],rows=>
          table(['成员','账号类型','登录方式','状态','操作'],rows.map(u=>[
            memberName(u),named(u.superAdmin?'超级管理员':'普通成员',department(u.department)),
            named(provider(u),u.mfaEnabled?'已绑定动态码':u.mustChangePassword?'待修改密码':'未绑定动态码'),
            u.offboarded?badge('已离职','id-off'):statusPill(u.enabled),memberActions(u)]))),primary('新增成员',()=>editAccount(),'plus'));
  }
  function departments(){
    const {departments}=snapshot.workspace;
    const sync=()=>{
      confirmAction('同步 LDAP 组织目录','按企业目录的稳定标识导入部门和成员。同名冲突将跳过，导入完成后请核对归属并分配项目。','同步目录',async()=>{
        const result=await request('/admin/sync',{});
        await refresh();
        return '目录同步完成。新增 '+result.created+'，更新 '+result.updated+'，跳过 '+result.skipped+'。';
      });
    };
    return section('组织与部门','部门表示组织归属，调整部门不会自动获得项目权限。',
      table(['部门','上级部门','直接成员','操作'],departments.map(d=>[named(d.name,d.key),
        departments.find(p=>p.key===d.parent)?.name||'顶级部门',
        snapshot.accounts.filter(u=>u.department===d.key).length,
        button('编辑',()=>organization('department',d))]),'暂未创建部门','添加部门后可在编辑成员时指定组织归属。'),
      status.ldapEnabled?button('同步企业目录',sync,'','reload'):null,
      primary('新建部门',()=>organization('department'),'plus'));
  }

  function grant(row,prefill={}){
    const w=snapshot.workspace;
    const users=accountOptions();
    if(!users.length)throw Error('请先新增普通成员。');
    if(!w.projects.length)throw Error('请先新建项目。');
    const role=field('role','项目角色',{items:[],wide:true});
    const guidance=note('');
    let current=row;
    const form=modal(row?'调整项目授权':'分配项目角色',
      '同一成员在一个项目中仅有一个角色。项目所有者对该项目有完整管理权限。',
      [field('username','成员',{items:linkOptions(users,row?.username),value:row?.username||prefill.username}),
       field('project','目标项目',{items:linkOptions(choices(w.projects),row?.project),value:row?.project||prefill.project}),
       role,box('id-wide',guidance),check('enabled','启用授权',row?.enabled??true)],
      '保存授权',data=>saveAdmin('grant',{project:data.project,username:data.username,role:data.role,
        enabled:!!data.enabled,version:current?.version??0},'项目授权已保存。'));
    const fields=form.elements;
    const describeRole=()=>{
      const key=fields.role.value;
      const custom=w.roles.find(r=>r.project===fields.project.value&&r.key===key);
      const existing=current&&!row?'将更新现有授权「'+roleName(current)+'」。':'';
      guidance.textContent=existing+(custom?'基于'+names[custom.baseRole]+'，应用 '+custom.rights.agents.length+' 项，文档 '+
        custom.rights.documents.length+' 项，工具对象 '+custom.rights.objects.length+' 项。'+
        (custom.baseRole==='REVIEWER'?'仅可审批，不能发起或执行调用。':'并发上限 '+custom.maxInFlight+'。'):
        ['VIEWER','DEVELOPER'].includes(key)?'内置开发者和使用者默认没有应用范围。请先创建自定义角色来指定可用应用。':
        key==='OWNER'?'可管理成员、权限、工具和发布策略。':'可进入项目管理界面，敏感操作仍需项目所有者批准。');
    };
    const setRoles=()=>{
      current=w.grants.find(g=>g.project===fields.project.value&&g.username===fields.username.value);
      fields.enabled.checked=current?.enabled??true;
      const scoped=w.roles.filter(r=>r.project===fields.project.value);
      const options=current?.reviewMember?choices(scoped.filter(r=>r.baseRole==='REVIEWER')):
        [...roles().reverse(),...choices(scoped)];
      fields.role.replaceChildren(...options.map(([key,name])=>new Option(name,key)));
      if(current)fields.role.value=current.role;
      describeRole();
    };
    fields.role.onchange=describeRole;
    fields.username.onchange=fields.project.onchange=setRoles;
    setRoles();
  }
  function editRole(role){
    const w=snapshot.workspace;
    if(!w.projects.length)throw Error('请先建立项目。');
    const scope=(key,label,example)=>field(key,label,{rows:2,wide:true,optional:true,placeholder:example,
      value:role?.rights[key].join('\n')});
    const split=value=>Array.from(new Set(value.split(/[,，\r\n]/).map(compact).filter(Boolean)));
    modal(role?'编辑自定义角色':'新建自定义角色',
      '基于项目角色授予精确范围。应用、文档与工具对象每行一项，也可用逗号分隔。编辑角色前请核对所有已绑定成员。',
      [field('project','所属项目',{items:linkOptions(choices(w.projects),role?.project),value:role?.project}),
       entityKey(role?.key,'角色标识'),entityName(role?.name),
       field('baseRole','基础角色',{items:[...roles().reverse().filter(([k])=>k!=='OWNER'),['REVIEWER',names.REVIEWER]],value:role?.baseRole,
         hint:'审批人仅可复核指定应用和工具对象，文档请留空。管理员可访问全部应用及文档。'}),
       field('maxInFlight','并发上限',{type:'number',min:1,max:1000,step:1,value:role?.maxInFlight??2}),
       scope('agents','应用标识','telco-line-desk'),
       scope('documents','知识库 / 文档','telco-line-guide/outage'),
       scope('objects','工具 / 业务对象','telco_lookup_ticket/WO-2026-001')],
      '保存角色',data=>saveAdmin('role',{name:compact(data.name),key:data.key,
        baseRole:data.baseRole,project:data.project,maxInFlight:Number(data.maxInFlight),
        rights:{agents:split(data.agents),documents:split(data.documents),objects:split(data.objects)},
        version:role?.version??0},'自定义角色已保存。'));
  }
  function assignments(){
    const w=snapshot.workspace;
    const departed=new Set(snapshot.accounts.filter(a=>a.offboarded).map(a=>a.username));
    const project=key=>w.projects.find(p=>p.key===key)?.name||key;
    return box('id-flow',
      section('项目成员','以项目为单位分配角色。停用授权后成员将无法再以该角色进入项目。',
        filterList('条授权','搜索成员、项目或角色',w.grants,
          g=>[g.username,g.project,project(g.project),roleName(g)],rows=>
            table(['账号','项目','角色','状态','操作'],rows.map(g=>[g.username,named(project(g.project),g.project),
              g.reviewMember?named(roleName(g),'已绑定 · '+g.reviewMember):roleName(g),statusPill(g.enabled),
              departed.has(g.username)?badge('已离职','id-off'):button('调整',()=>grant(g))]),'还没有项目授权','为普通成员指定项目与角色。')),
        primary('分配项目角色',()=>grant(),'plus')),
      section('自定义角色','先确定应用、文档及工具范围，再将角色分配给成员。',
        table(['角色','项目','基础角色','并发上限','操作'],w.roles.map(r=>[named(r.name,r.key),
          project(r.project),names[r.baseRole],r.maxInFlight,button('编辑',()=>editRole(r))]),
          '还没有自定义角色','内置角色始终可用。需要指定访问范围时，创建自定义角色。'),
        button('新建自定义角色',()=>editRole(),'','plus')));
  }

  function changePassword(){
    modal('更改密码','保存后所有登录会话将失效，请使用新密码重新登录。',
      [box('id-wide',currentPassword()),localPassword('password','新密码'),confirmation()],
      '保存新密码',async data=>{
        await request('/password',{currentPassword:data.currentPassword,password:passwordPair(data)});
        leave('密码已修改，请使用新密码登录。');
      });
  }
  function beginMfa(external){
    const form=modal('绑定验证器','使用支持 TOTP 的验证器。绑定密钥只在当前对话框显示，请勿发送给他人。',
      external?[]:[box('id-wide',currentPassword('password'))],
      '生成绑定密钥',async data=>{
        const result=await request('/mfa/start',{password:data.password||null});
        modal('输入动态码','在验证器中选择手动输入密钥，类型选基于时间。输入生成的 6 位动态码确认绑定。',
          [box('id-wide',E('code','id-ref',result.secret)),box('id-wide',otp())],
          '确认绑定',async data=>{
            await request('/mfa/confirm',{otp:data.otp});
            leave('验证器已绑定。请等待下一组动态码再登录。');
          });
      });
  }
  function disableMfa(external){
    modal('解除验证器','解除后需要重新登录。请使用当前有效、尚未使用过的动态码。',
      external?[box('id-wide',otp())]:[currentPassword('password'),otp()],'解除绑定',async data=>{
        await request('/mfa/disable',{password:data.password||null,otp:data.otp});
        leave('已解除验证器绑定，请重新登录。');
      });
  }
  function securityGate(){
    const reset=session.mustChangePassword;
    const supported=status.mfaAvailable;
    portal.replaceChildren(box('id-gate',
      box('id-square',glyph('permissions')),
      title(2,reset?'首次登录，请设置新密码':'请先绑定验证器'),
      note(reset?'使用临时密码完成身份核验，设置新密码后即可继续。':supported?
        '当前部署要求使用动态码。在绑定完成前，暂时不能进入工作台。':'请联系部署负责人配置 CW_MFA_KEY 后重新登录。'),
      actions(button('退出登录',logout),
        reset?primary('设置新密码',changePassword):supported?primary('绑定验证器',()=>beginMfa(session.external)):null)));
  }
  function personal(){
    const me=snapshot.me;
    const ext=!!(me.ldapSubject||me.oidcSubject||me.scim);
    return box('id-flow',
      section('登录方式','请勿将登录密码、验证码或验证器密钥用于项目 API。',
        box('id-settings',
          box('id-between',named(me.displayName,me.username),badge(provider(me))),
          me.superAdmin?null:departure.binding(snapshot.workspace.projects),
          box('id-between',named('登录密码',ext?'由企业身份服务管理。':'修改密码会撤销其他设备上的会话。'),
            !ext?button('修改密码',changePassword):null),
          box('id-between',named('验证器动态码',!status.mfaAvailable?
            '部署方需配置 CW_MFA_KEY，使用 Base64 编码的 32 字节随机密钥。':me.mfaEnabled?'已开启。每次登录使用新的 6 位动态码。':'绑定验证器后，每次登录都需要动态码。'),
            !status.mfaAvailable?badge('暂不可用','id-off'):me.mfaEnabled?
              (status.mfaRequired?badge('强制开启','id-ok'):button('解除绑定',()=>disableMfa(ext),'id-danger')):
              primary('绑定验证器',()=>beginMfa(ext))))),
      sessions());
  }
  function sessions(){
    function revoke(item){
      confirmAction('撤销会话','该会话及关联项目凭据将失效。请核对账号 '+item.username+' 与登录时间 '+date(item.createdAt)+'。','撤销会话',async()=>{
        await request('/revoke',{id:item.id});
        if(item.current)leave();
        else await refresh();
      });
    }
    return section('活动会话','撤销会话也会使相关工作台的登录授权失效。',
      table(['账号','登录时间','到期时间','操作'],snapshot.sessions.map(item=>[
        item.username,date(item.createdAt),date(item.expiresAt),
        item.current?badge('当前会话','id-ok'):button('撤销会话',()=>revoke(item),'id-danger')])));
  }
  function audit(){
    return section('登录与操作日志','记录最近的身份管理事件。时间按浏览器所在时区显示。',
      filterList('条事件','按账号、操作或对象筛选',snapshot.events,e=>[e.username,e.action,e.target],rows=>
        table(['发生时间','账号','操作','对象','结果'],rows.map(e=>[date(e.at),e.username,e.action,e.target,
          e.success?badge('成功','id-ok'):badge('失败','id-off')]))));
  }

  const pages={
    projects:['我的项目','home',projectCards],
    accounts:['成员管理','business',accounts],
    tenants:['租户与项目','layers',tenants],
    roles:['角色与授权','permissions',assignments],
    departments:['组织架构','flows',departments],
    audit:['操作日志','reviews',audit],
    personal:['账号安全','quality',personal]
  };
  function change(id){
    if(!snapshot)return;
    active=id;
    render();
    q('idHeading').focus({preventScroll:true});
    window.scrollTo(0,0);
  }
  function render(){
    const me=snapshot.me;
    const allowed=me.superAdmin?Object.keys(pages):['projects','personal','audit'];
    if(!allowed.includes(active))active='projects';
    const links=allowed.map(key=>{
      const [name,icon]=pages[key];
      const control=button(name,()=>change(key),'',icon);
      control.dataset.page=key;
      if(key===active)control.setAttribute('aria-current','page');
      return control;
    });
    const brand=document.querySelector('#shell .brand');
    const logo=box('id-logo',brand.querySelector('svg').cloneNode(true),'CloudWeave');
    logo.querySelector('linearGradient').id='idPortalWeft';
    logo.querySelector('rect').setAttribute('fill','url(#idPortalWeft)');
    const side=E('aside','id-side',logo,
      box('id-side-label','身份与访问'),E('nav','id-tabs',...links),
      box('id-profile',box('id-avatar',Array.from(me.displayName)[0]),memberName(me)));
    side.querySelector('nav').setAttribute('aria-label','身份与访问');
    const heading=title(1,pages[active][0]);
    heading.id='idHeading';
    heading.tabIndex=-1;
    const bar=box('id-bar',line(heading,badge(me.superAdmin?'超级管理员':'普通成员')),
      actions(button('刷新',refresh,'','reload'),button('退出登录',logout,'','logout')));
    const content=box('id-main',bar,pages[active][2]());
    content.setAttribute('role','main');
    portal.replaceChildren(side,content);
  }
  async function refresh(){
    const rev=++refreshId;
    if(!snapshot)portal.replaceChildren(box('id-gate',title(2,'正在加载身份与项目…')));
    try{
      const data=await request('/overview');
      if(!session||refreshId!==rev)return;
      snapshot=data;
      render();
    }catch(error){
      if(!session||refreshId!==rev)return;
      snapshot=null;
      portal.replaceChildren(box('id-gate',title(2,'暂时无法加载身份信息'),note(describe(error)),
        actions(button('退出登录',logout),primary('重新加载',refresh))));
    }
  }
  async function boot(){
    if(receiveWorkspace())return;
    const callback=takeCallback();
    access.replaceChildren(title(2,'正在核对登录方式…'));
    try{
      status=await request('/status',undefined,true);
      if(entry.hidden)return;
      if(callback)exchange(callback);
      else if(status.initialized)login();
      else if(status.setupEnabled)setup();
      else login('','尚未初始化平台账号。部署者可配置 CW_SETUP_TOKEN 后重启服务。已有项目令牌可直接使用。');
    }catch(e){
      access.replaceChildren(title(2,'账号服务暂不可用'),note(describe(e)),button('重试',boot));
    }
  }
  window.addEventListener('pageshow',event=>{
    if(event.persisted&&(session||document.body.classList.contains('signedIn')))location.reload();
  });
  boot();
})();
