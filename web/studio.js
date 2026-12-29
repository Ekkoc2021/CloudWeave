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
    const learning=el('learnEnabled').checked?{minRuns:+value('learnRuns'),minCalls:+value('learnCalls'),minCases:+value('learnCases'),minPercent:+value('learnPercent'),reviewers:+value('learnReviewers')}:null;
    const compactSkills=el('compactSkills').checked;
    if(!learning&&!compactSkills&&!discovery&&!delegate&&!skills.length&&!input&&!output&&!template&&!value('oneSkill')&&!value('allSkills'))return null;
    return {input,output,template,skills,discovery,delegate,learning,compactSkills,perSkillTokens:+value('oneSkill')||null,totalSkillTokens:+value('allSkills')||null};
  }
  function reset(){
    epoch++;currentRun=null;el('studioCancel').hidden=true;
    for(const id of ['studioAnswer','studioStatus','studioTrace','studioTimeline','studioThinking'])el(id).replaceChildren();
    return epoch;
  }
  function readDiscovery(){
    const skills=value('skillMatch'),tools=value('toolMatch');
    if(skills==='KEYWORD'&&tools==='KEYWORD')return null;
    if(!value('routeEmbedding'))throw Error('语义匹配需要已发布的向量模型版本');
    return {skills,tools,batchSize:+value('routeBatch'),embeddingRef:value('routeEmbedding'),minScore:+value('routeScore'),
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
    el('experienceList').replaceChildren();text('warmResult','');
    el('routeBatch').value=match?.batchSize??1;
    el('learnEnabled').checked=!!plan?.learning;
    el('learnCases').value=plan?.learning?.minCases??4;
    el('learnPercent').value=plan?.learning?.minPercent??90;
    el('learnReviewers').value=plan?.learning?.reviewers??2;
    el('feedbackList').replaceChildren();el('feedbackRun').value='';
    el('learnRuns').value=plan?.learning?.minRuns??3;
    el('learnCalls').value=plan?.learning?.minCalls??5;
    el('compactSkills').checked=!!plan?.compactSkills;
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
    for(const item of evt.result?.steps||[])showEvent(item);
    const detail={'studio.prepare':'匹配技能 '+((evt.skills||[]).join('、')||'无路由命中'),
      'agent.dispatched':'已派发子任务 '+evt.childRunId,'studio.search':'工具命中 '+(evt.names||[]).join('、'),
      'studio.fallback':'关键词降级 '+evt.reason,'tool.returned':'工具返回 '+evt.name,'step.started':'步骤 '+evt.step+' / '+evt.limit+' · '+evt.kind,
      'run.completed':'执行完成','run.started':'开始执行','run.failed':'执行失败','run.cancelled':'已停止'};
    if(detail[evt.type])el('studioTimeline').append(make('li',detail[evt.type]));
  }
  async function monitor(id,n){
    if(!/^[a-f0-9-]{36}$/.test(id))throw Error('请提供有效运行 ID');
    const path='/v1/runs/'+id;
    const thinking=modelThinking();
    el('studioThinking').replaceChildren(thinking.panel);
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
            thinking.observe(evt);
            showEvent(evt);
          }
        }
      }
      const [run,trace]=await Promise.all([api(path),api(path+'/trace')]);
      if(n!==epoch)return;
      thinking.finish(run);
      text('studioStatus',run.status+' · '+run.agentKey+' · '+run.releaseId);
      text('studioAnswer',run.answer||pretty(run.error)||'尚未完成，请重新读取');
      text('studioTrace',pretty({citations:run.citations,trace}));
    }catch(err){thinking.finish({status:'unknown'});throw err;}
    finally{if(n===epoch){currentRun=null;el('studioCancel').hidden=true;}}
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
      const run=await approvalFlow.start('studioApproval',k,body);
      if(!run)return;
      if(n===epoch)await monitor(run.runId,n);
    }catch(e){if(n===epoch)text('studioStatus',e.message);}
  }
  const click=(id,fn)=>listen(el(id),'click',fn);
  for(const [label,id] of [['基础与模型','studioSummary'],['指令与工具','instructions'],['技能路由','studioSkills'],['语义检索','smartRouting'],['经验学习','experiencePanel'],['子任务','agentTool'],['输入与输出','studioContracts'],['调试与记录','studioDebug']])
    el('studioJump').append(action(label,()=>workbench.locate(id),'quiet'));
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
  function agentKey(){
    const key=value('key');
    if(!/^[a-z][a-z0-9._-]{0,63}$/.test(key))throw Error('请先选择已发布应用');
    return key;
  }
  click('previewCompact',async()=>{
    const instructions=value('skillBody');
    const report=await api('/admin/skills/compact','POST',{instructions});
    if(value('skillBody')===instructions)text('compactResult',report.original+' → '+report.retained+' Token\n'+report.text);
  });
  click('warmPublished',async()=>{
    const key=agentKey(),visit=epoch;
    const contract=await api('/v1/agents/'+key+'/contract');
    if(key!==value('key')||visit!==epoch)return;
    const result=await api('/admin/agents/'+key+'/warm','POST',{release:contract.releaseId});
    if(key===value('key')&&visit===epoch)text('warmResult',result.candidates+' 个候选已就绪 · '+result.release);
  });
  click('reportIssue',async()=>{
    const id=value('feedbackRun'),visit=epoch;
    if(!/^[0-9a-f-]{36}$/i.test(id))throw Error('请填写运行 ID');
    await api('/v1/runs/'+id+'/feedback','POST',{reason:value('feedbackReason')});
    if(visit===epoch){el('feedbackRun').value='';await candidates();}
  });

  function examControls(card,row,url,valid){
    const cases=make('textarea');
    cases.rows=5;
    cases.placeholder='每行一道独立题，行首 + 表示适用，- 表示不适用。正反各至少两道，最多 12 道。';
    card.append(make('small','仅填可向项目管理员共享的测试题。题目会送给当前配置的模型，标签留在本项目。'),cases,action('发起独立评测',async()=>{
      if(!valid())return;
      const items=cases.value.trim().split(/\r?\n/).map(line=>{
        const m=line.trim().match(/^([+-])\s*(.+)$/);
        if(!m)throw Error('每行以 + 或 - 开头');
        return {question:m[2],apply:m[1]==='+'};
      });
      await api(url+'/tests','POST',{release:row.release,path:row.path,previous:row.quality.exam,cases:items});
      if(valid())await candidates();
    }));
  }

  function feedbackCards(issues,url,valid){
    const box=el('feedbackList');
    box.replaceChildren();
    for(const issue of issues){
      const card=make('article','','stack');
      const resolve=(text,resolution)=>action(text,async()=>{
        if(!valid()||!confirm(text+'？确认问题将隔离样本，关联技能仍为原版时也会停用。'))return;
        await api(url+'/'+issue.run+'/resolve','POST',{resolution});
        if(valid())await candidates();
      });
      card.append(make('strong','待处置 · '+issue.reason+' · '+issue.path),
        make('small',issue.run+' · '+(issue.publishedRef||'未发布')),
        resolve('确认问题','CONFIRMED'),resolve('驳回反馈','DISMISSED'));
      box.append(card);
    }
  }
  async function candidates(){
    const key=agentKey(),visit=epoch,box=el('experienceList'),url='/admin/agents/'+key+'/experience';
    const feedback='/admin/agents/'+key+'/feedback';
    const [rows,issues]=await Promise.all([api(url),api(feedback)]);
    const valid=()=>key===value('key')&&visit===epoch;
    if(!valid())return;
    box.replaceChildren();
    feedbackCards(issues,feedback,valid);
    if(!rows.length)box.append(make('small','暂无达标候选，请检查已发布的学习配置与成功样本数。'));
    for(const row of rows){
      const card=make('article','','stack');
      const state={APPROVED:'已批准',REJECTED:'已拒绝',PUBLISHED:'已发布',SUSPENDED:'已停用',PENDING:'待评测',EVALUATING:'评测中，请刷新',PAUSED:'负反馈待处理',FAILED:'未通过评测',STALE:'证据已变化',REVIEW:'待复核'}[row.state];
      card.append(make('strong',row.path+' · '+state),make('small',row.samples+' 条成功任务 · '+row.calls+' 次调用 · '+row.release),
        make('p',row.skill.instructions));
      const q=row.quality,score=q.score;
      card.append(make('small','复核赞成票 '+q.approvals+'/'+q.required+' · 待处置 '+q.unresolved+' · 发布时重新验权'));
      if(score)card.append(make('small','正确 '+score.correct+'/'+score.cases+' · 误触发 '+score.falsePositives+' · 漏选 '+score.misses+' · 无效 '+score.invalid));
      if(['PENDING','STALE','FAILED'].includes(row.state))examControls(card,row,url,valid);
      if(q.exam&&['PUBLISHED','REVIEW','APPROVED','REJECTED','SUSPENDED'].includes(row.state)||score){
        const detail=make('ol');
        card.append(action('逐题查看',async()=>{
          if(!valid())return;
          const cases=await api(url+'/tests/'+q.exam);
          if(valid())detail.replaceChildren(...cases.map(c=>make('li',c.question+' · 标注 '+(c.apply?'适用':'跳过')+' · 预测 '+(c.predicted||'跳过'))));
        }),detail);
      }
      const decide=(label,actionName)=>action(label,async()=>{
        if(!valid())return;
        let skillKey;
        if(actionName==='PUBLISH'){
          skillKey=prompt('填写新技能标识，发布后仍需手动绑定。');
          if(!skillKey)return;
        }else if(!confirm(label+'该路径？请核对评测结果，拒绝后本版本不可发布。'))return;
        await api(url,'POST',{release:row.release,path:row.path,action:actionName,exam:q.exam,skillKey});
        if(valid())await candidates();
      });
      if(['REVIEW','APPROVED'].includes(row.state))card.append(decide('批准','APPROVE'),decide('拒绝','REJECT'));
      if(row.state==='APPROVED')card.append(decide('发布为独立 Skill','PUBLISH'));
      if(row.publishedRef)card.append(make('strong',row.publishedRef+(row.state==='SUSPENDED'?' · 已隔离':' · 刷新工作台后可绑定')));
      box.append(card);
    }
  }
  click('readExperience',candidates);
  click('readTails',async()=>{
    const rows=await api('/admin/governance/tails');
    const ms=v=>v==null?'—':(v/1000).toFixed(1);
    el('tailRows').replaceChildren(...rows.map(r=>{
      const card=make('article','','stack');
      card.append(make('strong',r.id+' · 排队 '+r.queue_ms+' ms · 执行 '+r.execution_ms+' ms'),
        make('small','单位 ms ｜准入 '+ms(r.admission_us)+' ｜取连接 '+ms(r.acquire_us)+' ｜计费 '+ms(r.billing_us)+
        ' ｜库内预留等锁 '+ms(r.db_us)+' ｜结算等锁 '+ms(r.settle_lock_us)+' ｜预留 / 结算额外耗时 '+ms(r.reserve_extra_us)+' / '+ms(r.settle_extra_us)+' ｜推理 '+(r.service_ms??'—')+' ｜进程 GC '+(r.gc_ms??'—')));
      return card;
    }));
    if(!rows.length)text('tailRows','暂无完成任务');
  });
  return {read,load};
})();
