'use strict';
const studio=(()=>{
  let options=[], epoch=0, currentRun;
  const pretty=data=>JSON.stringify(data,null,2);
  const names=()=>value('inputNames').split(/[,，\s]+/).filter(Boolean);
  const closed=()=>({type:'object',properties:{},required:[],additionalProperties:false});
  const parse=id=>{
    if(!value(id))return null;
    try {
      const result=JSON.parse(value(id));
      if(!result||typeof result!=='object'||Array.isArray(result))throw Error();
      return result;
    }catch{throw Error('请核对 '+id+' 的 JSON 对象格式');}
  };
  function refresh(){
    const count=el('bindings').hidden?0:el('tools').querySelectorAll('.toolEnabled:checked').length;
    const summary=[value('mode'),value('modelRef')||'部署模型',
        el('retrieval').hidden?'未启用检索':value('knowledgeBase')||'待选知识库',
        count+' 个工具',el('studioRoutes').childElementCount+' 条技能路由',
        value('outputSchema')?'JSON 回答':'文本回答'];
    el('studioSummary').replaceChildren(...summary.map(v=>make('span',v)));
  }
  function variables(){
    const insert=token=>action(token,()=>{
      const field=el('promptTemplate');
      field.setRangeText(token,field.selectionStart,field.selectionEnd,'end');
      field.focus();
    });
    el('variables').replaceChildren(insert('{{message}}'),...names().slice(0,32).map(k=>insert('{{input.'+k+'}}')));
  }
  function add(rule={}){
    if(el('studioRoutes').childElementCount>=6)throw Error('最多六个技能');
    const row=make('div','','cwRoute'), select=make('select'), terms=make('input');
    select.setAttribute('aria-label','技能版本');terms.setAttribute('aria-label','触发词');
    select.append(new Option('选择发布版本',''),...options.map(([ref,name])=>new Option(name+' · '+ref,ref)));
    if(rule.ref&&!options.some(([ref])=>ref===rule.ref))select.append(new Option('停用 · '+rule.ref,rule.ref));
    select.value=rule.ref||'';terms.placeholder='常驻或输入关键词，逗号分隔';terms.value=(rule.any||[]).join('，');
    row.append(select,terms,action('移除',()=>{row.remove();refresh();}));
    el('studioRoutes').append(row);refresh();
  }
  function read(){
    const skills=[...el('studioRoutes').children].map(row=>{
      const ref=row.querySelector('select').value;
      if(!ref)throw Error('请选择技能版本或移除空行');
      return {ref,any:row.querySelector('input').value.split(/[,，]/).map(k=>k.trim()).filter(Boolean)};
    });
    if(skills.length&&(value('skill')||value('skillRef')))throw Error('使用多技能前请清空单技能绑定与内联规范');
    const input=parse('inputSchema'),output=parse('outputSchema'),template=value('promptTemplate');
    const discovery=readDiscovery(),delegate=readChild();
    if(!discovery&&!delegate&&!skills.length&&!input&&!output&&!template&&!value('oneSkill')&&!value('allSkills'))return null;
    return {input,output,template,skills,discovery,delegate,perSkillTokens:+value('oneSkill')||null,totalSkillTokens:+value('allSkills')||null};
  }
  function reset(){
    epoch++;currentRun=null;el('studioCancel').hidden=true;
    for(const id of ['studioAnswer','studioStatus','studioTrace','studioTimeline'])el(id).replaceChildren();
    return epoch;
  }
  function readDiscovery(){
    const skills=value('skillMatch'),tools=value('toolMatch');
    if(skills==='KEYWORD'&&tools==='KEYWORD')return null;
    if(!value('routeEmbedding'))throw Error('语义匹配需要已发布的向量模型版本');
    return {skills,tools,embeddingRef:value('routeEmbedding'),minScore:+value('routeScore'),
      skillTopK:+value('skillLimit'),toolTopK:+value('toolLimit'),keywordFallback:el('routeFallback').checked};
  }
  function readChild(){
    const agent=value('childKey'),release=value('childRelease');
    if(!agent)return null;
    if(!release)throw Error('请先锁定目标应用的发布版本');
    return {agent,release,purpose:value('childPurpose'),fields:value('childFields').split(/[,，\s]+/).filter(Boolean)};
  }
  el('childKey').addEventListener('change',()=>{el('childRelease').value='';});
  listen(el('pinChild'),'click',async()=>{
    const agent=value('childKey'),visit=epoch;
    if(!agent)throw Error('请先选择要委托的应用');
    const result=await api('/v1/agents/'+agent+'/contract');
    if(visit===epoch&&value('childKey')===agent)el('childRelease').value=result.releaseId;
  });
  function load(spec,skills,active,drafts){
    reset();const plan=spec?.studio;
    const match=plan?.discovery,child=plan?.delegate;
    el('skillMatch').value=match?.skills||'KEYWORD';el('toolMatch').value=match?.tools||'KEYWORD';
    optionList('routeEmbedding',[['','请选择模型'],...modelOptions('EMBEDDING')],match?.embeddingRef||'');
    el('routeScore').value=match?.minScore??0.72;el('skillLimit').value=match?.skillTopK??2;
    el('toolLimit').value=match?.toolTopK??3;el('routeFallback').checked=!!match?.keywordFallback;
    const children=drafts.filter(d=>d.agentKey!==value('key')).map(d=>[d.agentKey,d.name+' · '+d.agentKey]);
    optionList('childKey',[['','不派发'],...children],child?.agent||'');
    el('childRelease').value=child?.release||'';el('childPurpose').value=child?.purpose||'';
    el('childFields').value=(child?.fields||[]).join(',');
    options=skills.filter(r=>r.enabled).map(r=>[refOf(r),r.config.name]);
    el('studioRoutes').replaceChildren();
    (plan?.skills||[]).forEach(add);
    el('promptTemplate').value=plan?.template||'';
    for(const side of ['input','output'])el(side+'Schema').value=plan?.[side]?pretty(plan[side]):'';
    el('oneSkill').value=plan?.perSkillTokens??'';el('allSkills').value=plan?.totalSkillTokens??'';
    el('studioRun').disabled=!active;variables();refresh();
  }
  function modify(remove){
    const side=value('fieldSide'),id=side+'Schema',name=value('fieldName'),type=value('fieldType');
    if(!/^[A-Za-z][A-Za-z0-9_]{0,47}$/.test(name)||['constructor','prototype'].includes(name))throw Error('请输入合法字段名');
    const obj=parse(id)||closed();
    obj.required=(obj.required||[]).filter(k=>k!==name);
    if(remove)delete obj.properties[name];
    else{
      obj.properties[name]=type==='object'?closed():type==='array'?{type,items:{type:'string'}}:{type};
      if(el('fieldRequired').checked)obj.required.push(name);
    }
    el(id).value=pretty(obj);
    if(side==='input'){el('inputNames').value=Object.keys(obj.properties).join(',');variables();}
    refresh();
  }
  function sample(){
    const message=value('testMessage');if(!message)throw Error('请填写测试消息');
    const inputs=Object.fromEntries(Object.entries(parse('testInputs')||{}).map(([k,v])=>[k,typeof v==='string'?v:JSON.stringify(v)]));
    return {message,inputs};
  }
  function showEvent(evt){
    const detail={'studio.prepare':'匹配技能 '+((evt.skills||[]).join('、')||'无路由命中'),
      'agent.dispatched':'已派发子任务 '+evt.childRunId,'studio.search':'工具命中 '+(evt.names||[]).join('、'),
      'studio.fallback':'关键词降级 '+evt.reason,'studio.tool':'工具返回 '+evt.name,'step.started':'步骤 '+evt.step+' / '+evt.limit+' · '+evt.kind,
      'run.completed':'执行完成','run.started':'开始执行','run.failed':'执行失败','run.cancelled':'已停止'};
    if(detail[evt.type])el('studioTimeline').append(make('li',detail[evt.type]));
  }
  async function monitor(id,n){
    if(!/^[a-f0-9-]{36}$/.test(id))throw Error('请提供有效运行 ID');
    const path='/v1/runs/'+id;
    currentRun=id;el('studioRunId').value=id;el('studioCancel').hidden=false;
    text('studioStatus','正在读取实际执行事件…');
    try{
      const stream=await api(path+'/events','GET',undefined,{},true);
      if(stream){
        const reader=stream.body.pipeThrough(new TextDecoderStream()).getReader();
        let pending='',seq=0;
        for(;;){
          const part=await reader.read();
          if(n!==epoch){await reader.cancel();return;}
          if(part.done)break;
          const frames=(pending+part.value).split(/\r?\n\r?\n/);pending=frames.pop();
          for(const block of frames){
            const line=block.split(/\r?\n/).find(s=>s.startsWith('data: '));if(!line)continue;
            const evt=JSON.parse(line.slice(6));
            if(evt.seq!==++seq)throw Error('事件未连续，请重新读取运行记录');
            showEvent(evt);
          }
        }
      }
      const [run,trace]=await Promise.all([api(path),api(path+'/trace')]);
      if(n!==epoch)return;
      text('studioStatus',run.status+' · '+run.agentKey+' · '+run.releaseId);
      text('studioAnswer',run.answer||pretty(run.error)||'尚未完成，请重新读取');
      text('studioTrace',pretty({citations:run.citations,trace}));
    }finally{if(n===epoch){currentRun=null;el('studioCancel').hidden=true;}}
  }
  async function debug(mode){
    const n=reset();
    try{
      if(mode==='replay')return await monitor(value('studioRunId'),n);
      const k=key('key'),body=sample();
      if(mode==='preview'){
        const result=await api('/admin/agents/'+k+'/preflight','POST',{spec:readAgentSpec(),sample:body});
        if(n===epoch){text('studioStatus','预检通过 · 未调用模型与工具');text('studioAnswer',pretty(result));}
        return;
      }
      const run=await api('/v1/agents/'+k+'/runs','POST',body,{'Idempotency-Key':crypto.randomUUID()});
      if(n===epoch)await monitor(run.runId,n);
    }catch(e){if(n===epoch)text('studioStatus',e.message);}
  }
  const click=(id,fn)=>listen(el(id),'click',fn);
  for(const [label,id] of [['基础与模型','studioSummary'],['指令与工具','instructions'],['技能路由','studioSkills'],['语义检索','smartRouting'],['子任务','agentTool'],['输入与输出','studioContracts'],['调试与记录','studioDebug']])
    el('studioJump').append(action(label,()=>el(id).scrollIntoView({block:'center'}),'quiet'));
  el('inputNames').addEventListener('input',variables);
  el('settings').addEventListener('change',refresh);
  click('studioAddSkill',()=>add());click('upsertField',()=>modify(false));click('removeField',()=>modify(true));
  click('inputFromNames',()=>{
    if(!names().length)throw Error('请先声明业务参数');
    if(value('inputSchema')&&!confirm('确定替换当前输入契约？'))return;
    const obj=closed();obj.required=names();
    obj.properties=Object.fromEntries(names().map(k=>[k,{type:'string',minLength:1,maxLength:512}]));
    el('inputSchema').value=pretty(obj);
  });
  click('outputExample',()=>{
    if(value('outputSchema')&&!confirm('确定替换当前输出契约？'))return;
    el('outputSchema').value=pretty({...closed(),required:['answer'],properties:{answer:{type:'string',minLength:1}}});refresh();
  });
  click('studioPreview',()=>debug('preview'));click('studioRun',()=>debug('run'));click('studioReplay',()=>debug('replay'));
  click('studioCancel',async()=>{if(currentRun)await api('/v1/runs/'+currentRun+'/cancel','POST');});
  return {read,load};
})();
