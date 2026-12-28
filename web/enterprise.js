'use strict';
const enterpriseTools=(()=>{
  let routes=[],generation=0;
  function details(schema){
    const box=make('details');
    box.append(make('summary','查看接口与参数契约'),make('pre',JSON.stringify(schema,null,2)));
    return box;
  }
  function render(){
    const op=routes[Number(value('httpRoute'))];
    el('httpSubmit').disabled=!op||!!op.issue;
    text('httpBoundary',op?(op.issue||'授权对象 '+op.field+' · 允许字段 '+op.fields.join('、')+Object.entries(op.joint||{}).map(([name,path])=>' · 联合授权 '+name+' '+path).join('')):'');
    const schema=op&&!op.issue&&(op.schema||{type:'object',additionalProperties:false,
      properties:{[op.field]:{type:'string',minLength:1,maxLength:128}},required:[op.field]});
    el('httpSchema').value=schema?JSON.stringify(schema,null,2):'';
  }
  async function list(doc){
    const n=++generation;routes=[];el('httpRoute').replaceChildren();render();
    const result=await (doc?api('/admin/http-tools/preview','POST',{source:doc}):api('/admin/http-tools'));
    if(n!==generation)return;
    routes=result;
    text('httpNote',!routes.length?(doc?'没有匹配到获准操作':'当前项目未登记只读 HTTP 路由，请由部署方配置 cw.enterprise.http'):'匹配 '+routes.length+' 个操作，请核对路径、授权字段和返回范围');
    el('httpRoute').replaceChildren(...routes.map((r,i)=>new Option((r.issue?'不可导入 · ':'')+r.server+'_'+r.remote+' · '+r.method+' '+r.path,i)));
    render();
  }
  listen(el('httpRoute'),'change',render);
  listen(el('httpFile'),'change',async()=>{
    const file=el('httpFile').files[0];if(!file)return;
    if(file.size>262144)throw Error('文件不能超过 256 KiB');
    el('httpDocument').value=await file.text();
  });
  listen(el('httpImport'),'click',()=>{if(!value('httpDocument'))throw Error('请先填写接口规范');return list(value('httpDocument'));});
  listen(el('httpManual'),'click',()=>list());
  listen(el('httpForm'),'submit',async()=>{
    const op=routes[Number(value('httpRoute'))];if(!op||op.issue)throw Error('请选择可登记的接口');
    const proposal={server:op.server,remote:op.remote,purpose:value('httpPurpose'),exclusion:value('httpExclusion'),
      example:value('httpExample'),maxChars:Number(value('httpChars')),reconnect:false};
    await api('/admin/http-tools/registrations','POST',{proposal,schema:JSON.parse(value('httpSchema')),pointer:value('httpPointer')});
    el('httpForm').reset();el('httpDocument').value='';el('httpFile').value='';
    await loadCapabilities();notify('已提交，需由另一位项目所有者审批');
  });
  return {details,load:()=>list()};
})();
