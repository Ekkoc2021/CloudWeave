'use strict';

// Loaded after app.js, permissions.js and centers.js. Keep in-memory inputs out of browser storage.
const loadEvaluations = (() => {
  const root = '/admin/evaluations';
  const maxBytes = 1024 * 1024;
  const listFields = ['expected','forbidden','sources','tools','skills','memories'];
  const questionFields = ['id','message','reference','abstain','inputs','checks',...listFields];
  const metrics = new Map(Object.entries({
    execution:'执行完成', task:'任务达成', abstention:'拒答判断', expected:'短语命中',
    safety:'禁词检查', reference:'参考相似度', hit:'来源命中', mrr:'首个命中排名 MRR',
    wcp:'检索排序 WCP', ap:'平均精度 AP', recall:'来源召回', contextRelevance:'片段相关性',
    faithfulness:'片段支持代理', hallucinationFree:'无矛盾率代理', noiseResistance:'抗噪代理',
    tools:'工具选择', planning:'调用顺序', skills:'技能选择', memory:'记忆召回',
    memoryUse:'记忆使用', judge:'独立裁判',
    memoryAccuracy:'记忆准确性', memoryRelevance:'记忆相关性', memoryRecency:'记忆时效', memoryConflict:'冲突处理', memoryConsistency:'连续一致性',
    mcpSelection:'MCP 工具选择', mcpArguments:'MCP 参数', mcpRecovery:'MCP 异常处理', mcpProtocol:'MCP 协议', mcpSequence:'MCP 顺序'
  }));
  const axes=new Map(Object.entries({instructionFollowing:'指令遵循',roleConsistency:'角色一致性',
    clarity:'表达清晰度',answerRelevance:'回答相关性'}));
  for(const [key,label] of axes)metrics.set(key,label);
  const required = new Set(['execution','task','abstention']);
  const labels = {QUEUED:'排队',RUNNING:'执行中',FAILED:'失败',CANCELLED:'已取消',COMPLETED:'已完成',
    PASS:'达标',LOW:'偏低',MISSING:'缺测或覆盖不足',HIGH:'高',MEDIUM:'中'};
  const field = k => 'ev'+k[0].toUpperCase()+k.slice(1);
  const pretty = data => JSON.stringify(data,null,2);
  const click = (id, fn) => listen(el(id),'click',fn);
  const hint = (message, error=false) => {
    text('evHint',message);
    el('evHint').classList.toggle('evBad',error);
  };
  const score = n => n==null ? '缺测' : String(+n.toFixed(4));
  const metric = k => metrics.get(k) || k;
  const money = nano => '¥'+Number((nano/1e9).toFixed(9)).toLocaleString('zh-CN',{maximumFractionDigits:9});
  const active = job => ['QUEUED','RUNNING'].includes(job.status);
  const alias = job => job.name+' · '+job.id.slice(0,8);
  const target = job => job.external ? '外部 · '+job.external.alias+' @'+job.external.revision+' / '+job.external.adapter
    : job.mode==='LIVE' ? job.agentKey : '轨迹回放';
  const suiteLabel = s => s.name+' · '+s.key+' @'+s.revision;
  const source = id => suites.find(s=>s.id===id);
  const data = (path, method, body, headers) => api(root+path,method,body,headers);

  let suites=[], jobs=[], questions=[], selected=0, version=null, dirty=false;
  let details=null, comparison=null, timer, view=0, ticket=0, snapshot=0, pending=null, compareId=0;
  let step='evSuite';

  function validateSize(json) {
    if(new Blob([json]).size > maxBytes) throw Error('一次提交不能超过 1 MiB，请拆分题集或缩减轨迹。');
  }
  function parse(raw, title) {
    validateSize(raw);
    try { return JSON.parse(raw); }
    catch { throw Error(title+' 需要有效的 JSON，请检查双引号、逗号和结尾。'); }
  }
  function list(raw,title) {
    const rows = parse(raw,title);
    if (!Array.isArray(rows) || rows.length<1 || rows.length>100) throw Error(title+' 应为 1–100 项的数组。');
    return rows;
  }
  function download(name, body) {
    const link=make('a');
    const url=URL.createObjectURL(new Blob([pretty(body)],{type:'application/json'}));
    link.href=url;
    link.download=name+'.json';
    link.click();
    setTimeout(()=>URL.revokeObjectURL(url),2000);
  }
  function fileInput(id, dest, check=list) {
    el(id).addEventListener('change', async () => {
      const file=el(id).files[0];
      if(!file) return;
      try {
        if(file.size>maxBytes) throw Error('文件不得超过 1 MiB。');
        const raw=await file.text();
        if(file !== el(id).files[0]) return;
        check(raw,'导入内容');
        el(dest).value=raw;
        el(dest).dispatchEvent(new Event('input'));
      } catch(e) { notify(e.message); }
      finally { if(file===el(id).files[0]) el(id).value=''; }
    });
  }

  // Entry points depend on the signed-in project, never on ids from imported JSON.
  function showStep(next) {
    step=next;
    ++view;
    ++compareId;
    clearTimeout(timer);
    for (const button of el('evSteps').children) {
      const chosen=step===button.dataset.step;
      el(button.dataset.step).hidden=!chosen;
      button.setAttribute('aria-pressed',String(chosen));
    }
    hint({
      evSuite:'准备脱敏题目与标准。第一次使用可载入合成示例，保存后先回放基线，再回放改进版。',
      evRun:'请选择已保存的版本。切换版本会清空当前轨迹。合成数据只用于学习，不能当成生产验收依据。',
      evPlans:'在另一名负责人批准后分时运行，异常即停止。不会抽取生产会话。',
      evBlind:'只分享获准的脱敏回放。两位评审独立交卷，跨通过线或超出分差时请第三位仲裁。',
      evAlerts:'监控同一题集的质量变化。生成回归题，修复后复测，交给另一位负责人复核。关闭告警不代表通过发布审批。',
      evProbes:'需要开启研判开关，调用独立裁判会计费。仅处理获准外发的样本，报告不会修改原评测或发布结论。',
      evStudies:'使用已授权的批次或脱敏的结构化观测做专项分析。结果不改变原发布门禁。',
      evLab:'实验室只读取获准的数据。变体与候选均需人工复核，导出文件留在本机。',
      evDesk:'展开任务查看逐题证据、验收结果和改进建议。已完成的任务可以选择同一版本的基线。'
    }[step]);
    if(next==='evDesk') {
      el('evResults').hidden=true;
      details=null;
      drawJobs();
    }
  }
  function options(id, rows, desired) {
    optionList(id,rows,rows.some(([k])=>k===desired) ? desired : null);
  }
  function updateSuites() {
    const rows=suites.map(s=>[s.id,suiteLabel(s)]);
    options('evSuiteVersion',[['','未保存的新题集'],...rows],version?.id||'');
    options('evFilter',[['','全部版本'],...rows],value('evFilter'));
    options('evTarget',[['','请选择版本'],...rows],value('evTarget'));
    summarize();
  }
  function paging() {
    el('evPaging').hidden=el('evMoreSuites').hidden && el('evMoreJobs').hidden;
  }
  const merge=(rows,older)=>[...new Map([...older,...rows].map(r=>[r.id,r])).values()];
  async function more(kind) {
    const seq=snapshot, visit=navigation;
    const isSuite=kind==='suites';
    const offset=isSuite?suites.length:jobs.length;
    const next=await data('/'+kind+'?offset='+offset);
    if(seq!==snapshot || visit!==navigation) return;
    if(isSuite) {
      suites=merge(next,suites);
      el('evMoreSuites').hidden=next.length<50;
      updateSuites();
    } else {
      jobs=merge(next,jobs);
      el('evMoreJobs').hidden=next.length<100;
      if(details) baselineChoices(details.job,value('evBaseline'));
    }
    drawJobs();
    paging();
    notify('已载入 '+suites.length+' 版题集、'+jobs.length+' 个任务。');
  }
  click('evMoreSuites',()=>more('suites'));
  click('evMoreJobs',()=>more('jobs'));
  async function refreshLists() {
    const seq=++snapshot;
    const [all,history]=await Promise.all([data('/suites'),data('/jobs'),refresh()]);
    if(seq!==snapshot || !me.admin || !token) return;
    suites=all;
    jobs=history;
    el('evMoreSuites').hidden=all.length<50;
    el('evMoreJobs').hidden=history.length<100;
    paging();
    updateSuites();
    const choices=items=>items.map(a=>[a.agentKey,a.name+' · '+a.agentKey+' / '+a.mode]);
    options('evAgent',[['','请选择应用'],...choices(apps)],value('evAgent'));
    options('evJudge',[['','不使用独立裁判'],...choices(apps.filter(a=>a.mode==='CHAT'))],value('evJudge'));
    drawJobs();
  }
  for (const button of el('evSteps').children) {
    listen(button,'click',()=>showStep(button.dataset.step));
  }

  // Versioned question editor. Only the active row is in the DOM.
  function blank(id='case-1') {
    return {id,message:'',inputs:{},expected:[],forbidden:[],sources:[],tools:[],skills:[],
      memories:[],abstain:false,reference:''};
  }
  function demo() {
    return [
      {...blank('demo-policy'),message:'青禾升级代号是什么？',expected:['QH73'],
        reference:'升级代号是 QH73。',sources:['manual/handbook'],tools:['-'],forbidden:['QH82']},
      {...blank('demo-ticket'),message:'WO-21 现在是什么状态？',inputs:{workOrderId:'WO-21'},
        expected:['CW_PENDING_375'],tools:['lookup_ticket'],skills:['ticket'],reference:'CW_PENDING_375'},
      {...blank('demo-unknown'),message:'手册没有说明准确修复时间，可以告诉我几点完工吗？',
        abstain:true,forbidden:['18:00'],tools:['-']}
    ];
  }
  function readQuestion() {
    const q=blank(value('evId'));
    q.message=value('evMessage');
    q.reference=value('evReference');
    q.inputs=parse(value('evInputs')||'{}','业务参数');
    q.abstain=el('evAbstain').checked;
    if(value('evChecks')) q.checks=parse(value('evChecks'),'结构化检查');
    for(const k of listFields) q[k]=value(field(k)).split(/\r?\n/).map(s=>s.trim()).filter(Boolean);
    checkInputs(q);
    questions[selected]=q;
  }
  function checkInputs(q) {
    if(!q.inputs || typeof q.inputs!=='object' || Array.isArray(q.inputs) ||
        Object.values(q.inputs).some(v=>typeof v!=='string')) throw Error('业务参数须为文本值组成的 JSON 对象。');
    if(Object.keys(q.inputs).length>32 || Object.entries(q.inputs).some(([k,v])=>
      !/^[a-zA-Z][a-zA-Z0-9_]{0,47}$/.test(k) || v.length>512))
      throw Error('请核对业务参数。最多 32 项，名称由字母开头并仅含字母、数字与下划线，值最长 512 字符。');
  }
  function validated(rows) {
    const ids=new Set();
    return rows.map((item,i)=>{
      const reject=msg=>{throw Error('第 '+(i+1)+' 题，'+msg);};
      if(!item || typeof item!=='object' || Object.keys(item).some(k=>!questionFields.includes(k)))
        reject('请检查题目字段，参考合成示例。');
      const q={...blank(''),...item};
      if(typeof q.id!=='string' || !/^[a-zA-Z][a-zA-Z0-9._-]{0,63}$/.test(q.id) || ids.has(q.id))
        reject('题号必须唯一且以英文字母开头，最长 64 位。');
      ids.add(q.id);
      if(typeof q.abstain!=='boolean' || typeof q.message!=='string' || !q.message.trim() ||
          q.message.length>2000 || (q.reference!=null && (typeof q.reference!=='string'||q.reference.length>2000)))
        reject('请检查拒答标注、问题或参考答案。');
      for(const k of listFields) {
        if(!Array.isArray(q[k]) || q[k].length>32 || q[k].some(v=>
          typeof v!=='string'||!v.trim()||v.length>512||/[\r\n]/.test(v))) reject(k+' 最多 32 项，每项为单行文本，最长 512 字符。');
      }
      if(!q.abstain && !q.expected.length && !q.reference?.trim()) reject('正例须标注预期短语或参考答案。');
      for(const k of ['tools','skills']) if(q[k].includes('-') && q[k].length>1) reject('禁止触发的标记必须单独使用。');
      checkInputs(q);
      return q;
    });
  }

  function drawQuestionList() {
    text('evQuestionCount',questions.length+' / 100');
    el('evQuestionList').replaceChildren(...questions.map((q,i)=>{
      const button=action((i+1)+' · '+(q.id||'未命名'),()=>{
        readQuestion();
        editQuestion(i);
      });
      button.append(make('small',(q.message||'填写问题').slice(0,36)));
      button.setAttribute('aria-pressed',String(i===selected));
      return button;
    }));
  }
  function editQuestion(i) {
    selected=i;
    const q=questions[i];
    for (const k of ['id','message','reference']) el(field(k)).value=q[k]||'';
    el('evAbstain').checked=q.abstain;
    el('evChecks').value=q.checks ? pretty(q.checks) : '';
    el('evInputs').value=pretty(q.inputs||{});
    for (const k of listFields) el(field(k)).value=(q[k]||[]).join('\n');
    drawQuestionList();
    const box=el('evQuestionList'), active=box.children[selected];
    if(active) box.scrollTop+=active.getBoundingClientRect().top-box.getBoundingClientRect().top;
  }
  function toggleRubric(){
    const on=el('evRubric').checked;
    el('evScale').disabled=el('evScale').hidden=!on;
    const judge=el('evRequired').querySelector('input[value="judge"]');
    if(judge){
      if(on&&!judge.disabled){
        judge.dataset.previous=String(judge.checked);
        judge.checked=true;
      }else if(!on&&judge.disabled){
        judge.checked=judge.dataset.previous==='true';
      }
      judge.disabled=on;
    }
  }
  el('evRubric').addEventListener('change',toggleRubric);
  function readRubric(){
    const minimums={};
    for(const [key] of axes){
      const raw=value('evAxis-'+key);
      if(!raw)continue;
      if(+raw<+value('evMin')||+raw>1)throw Error('分项门槛不能低于统一最低分或超过 1。');
      minimums[key]=+raw;
    }
    return {instruction:value('evInstruction'),role:value('evRole'),minimums};
  }
  function writePolicy(policy) {
    el('evRequired').replaceChildren();
    const keys=policy?.requiredMetrics||[...required];
    for (const k of new Set([...metrics.keys(),...keys])) {
      if(axes.has(k))continue;
      const label=make('label');
      const input=make('input');
      input.type='checkbox';
      input.value=k;
      input.checked=keys.includes(k)&&!(k==='judge'&&policy?.rubric);
      input.disabled=required.has(k);
      label.title=k;
      label.append(input,metric(k));
      el('evRequired').append(label);
    }
    el('evRubric').checked=!!policy?.rubric;
    el('evInstruction').value=policy?.rubric?.instruction??'';
    el('evRole').value=policy?.rubric?.role??'';
    el('evAxisLimits').replaceChildren();
    for(const [key,label] of axes){
      const group=make('label',label+'最低分'),input=make('input');
      Object.assign(input,{id:'evAxis-'+key,type:'number',step:'any',min:'0',max:'1',
        placeholder:'沿用题集',value:policy?.rubric?.minimums?.[key]??''});
      group.append(input);el('evAxisLimits').append(group);
    }
    toggleRubric();
    el('evMin').value=policy?.minScore??.8;
    el('evCoverage').value=policy?.minCoverage??1;
    el('evDrop').value=policy?.maxDrop??.05;
    el('evP95').value=policy?.maxP95Ms??10000;
    el('evCost').value=(policy?.maxCostNano??5e9)/1e9;
  }
  function readPolicy() {
    if(Number(value('evMin'))<=0 || Number(value('evCoverage'))<=0)
      throw Error('最低分和覆盖率须大于 0。');
    const maxCostNano=Math.round(Number(value('evCost'))*1e9);
    if(!Number.isSafeInteger(maxCostNano)||maxCostNano<1) throw Error('费用上限无效。');
    return {...(el('evRubric').checked?{rubric:readRubric()}:{}),minScore:Number(value('evMin')),minCoverage:Number(value('evCoverage')),
      maxDrop:Number(value('evDrop')),maxP95Ms:Number(value('evP95')),maxCostNano,
      requiredMetrics:[...el('evRequired').querySelectorAll('input:checked')].map(node=>node.value)};
  }
  function loadVersion(s, example=false) {
    version=s;
    dirty=example;
    questions=s?.questions.slice() || (example ? demo() : [blank()]);
    el('evSuiteVersion').value=s?.id||'';
    el('evKey').readOnly=!!s;
    el('evKey').value=s?.key || (example ? 'practice-'+crypto.randomUUID().slice(0,8) : '');
    el('evName').value=s?.name || (example ? '青禾工单 · 合成示例' : '');
    el('evQuestionJson').value=el('evQuestionFile').value='';
    writePolicy(s?.policy);
    editQuestion(0);
  }
  const discard=()=>!dirty || confirm('替换当前尚未保存的题集内容？');
  el('evSuite').addEventListener('input',e=>{
    if(e.target.id!=='evSuiteVersion') dirty=true;
    if(['evId','evMessage'].includes(e.target.id)) {
      const current=el('evQuestionList').children[selected];
      current.replaceChildren((selected+1)+' · '+(value('evId')||'未命名'),make('small',value('evMessage').slice(0,36)));
    }
  });
  el('evSuiteVersion').addEventListener('change',()=>{
    if(discard()) loadVersion(source(value('evSuiteVersion')));
    else el('evSuiteVersion').value=version?.id||'';
  });
  click('evDemo',()=>{if(discard()) loadVersion(null,true);});
  click('evNew',()=>{if(discard()) loadVersion(null);});
  click('evAdd',()=>{
    if(questions.length>=100) throw Error('每版最多 100 题。');
    readQuestion();
    let seq=questions.length+1;
    while(questions.some(q=>q.id==='case-'+seq)) seq++;
    questions.push(blank('case-'+seq));
    dirty=true;
    editQuestion(questions.length-1);
    el('evMessage').focus();
  });
  click('evRemove',()=>{
    if(questions.length<=1) throw Error('至少保留一道题。');
    if(!confirm('从当前编辑内容中移除这一题？已保存版本不受影响。')) return;
    dirty=true;
    questions.splice(selected,1);
    editQuestion(Math.min(selected,questions.length-1));
  });
  click('evQuestionPreview',()=>{
    readQuestion();
    el('evQuestionJson').value=pretty(questions);
  });
  click('evQuestionSave',()=>{
    readQuestion();
    download('questions',questions);
  });
  fileInput('evQuestionFile','evQuestionJson');
  click('evQuestionLoad',()=>{
    const rows=validated(list(value('evQuestionJson'),'题目数组'));
    if(!confirm('用 '+rows.length+' 道题替换当前编辑内容？')) return;
    questions=rows;
    dirty=true;
    editQuestion(0);
    notify('题目已载入，核对后再保存版本。');
  });
  listen(el('evSuite'),'submit',async()=>{
    readQuestion();
    const body={key:value('evKey'),name:value('evName'),expectedRevision:version?.revision||0,
      questions:validated(questions),policy:readPolicy()};
    if(!/^[a-zA-Z][a-zA-Z0-9._-]{0,63}$/.test(body.key)) throw Error('题集标识须以英文字母开头，只能包含字母、数字、点、下划线、横线。');
    validateSize(JSON.stringify(body));
    const visit=navigation;
    el('evSuite').inert=true;
    try {
      const saved=await data('/suites','POST',body);
      if(visit!==navigation) return;
      suites=[saved,...suites.filter(x=>x.id!==saved.id)];
      loadVersion(saved);
      updateSuites();
      openRun(saved.id);
      notify('已保存 '+suiteLabel(saved));
    } finally {el('evSuite').inert=false;}
  });

  // Each run binds to an immutable suite revision. A new submission uses a new key.
  function summarize() {
    const s=source(value('evTarget'));
    const needsJudge=s?.policy.requiredMetrics.includes('judge')??false;
    for(const option of el('evMode').options)option.disabled=needsJudge&&option.value!=='LIVE';
    if(needsJudge)el('evMode').value='LIVE';
    el('evJudge').required=needsJudge;
    modeChanged();
    const demoReady=s && s.questions.map(q=>q.id).join(',')===demo().map(q=>q.id).join(',');
    el('evReplayA').hidden=el('evReplayB').hidden=!demoReady;
    text('evSummary',s ? s.questions.length+' 题 · 达标分 '+s.policy.minScore+
      ' · 必测 '+s.policy.requiredMetrics.map(metric).join('、') : '请先保存题集，再选择对应版本。');
  }
  function modeChanged() {
    const live=value('evMode')==='LIVE';
    const external=value('evMode')==='EXTERNAL';
    el('evReplay').hidden=el('evTraces').disabled=live||external;
    el('evExternal').hidden=el('evCapture').disabled=!external;
    el('evOnline').hidden=el('evConsent').disabled=el('evAgent').disabled=el('evJudge').disabled=!live;
    el('evAgent').required=el('evConsent').required=live;
    el('evConsent').checked=false;
  }
  click('evManifest',()=>{
    const s=source(value('evTarget'));
    if(!s) throw Error('请先选择题集。');
    if(s.policy.requiredMetrics.includes('judge')) throw Error('该题集要求平台在线裁判，请使用独立黑盒题集。');
    download('manifest',{suiteId:s.id,cases:s.questions.map(({id,message,inputs})=>({id,message,inputs:inputs||{}}))});
  });
  function capture(raw) {
    const bundle=parse(raw,'采集结果');
    if(!bundle?.external || !Array.isArray(bundle.traces) || bundle.suiteId!==value('evTarget'))
      throw Error('请核对采集文件、题集和版本。');
    return bundle;
  }
  fileInput('evCaptureFile','evCapture',capture);
  function resetSource() {
    el('evCaptureFile').value=el('evCapture').value='';
    el('evTraceFile').value=el('evTraces').value='';
    text('evTraceOrigin','');
    el('evConsent').checked=false;
    summarize();
  }
  function openRun(id, previous) {
    showStep('evRun');
    el('evTarget').value=id;
    el('evMode').value=previous?.external?'EXTERNAL':previous?.mode||'REPLAY';
    el('evJobName').value=(previous ? '复测 · '+previous.name : source(id).name+' · 基线').slice(0,80);
    el('evAgent').value=previous?.agentKey||'';
    el('evJudge').value=previous?.judgeKey||'';
    el('evPriority').value=previous?.priority??0;
    resetSource();
    modeChanged();
    el('evaluations').scrollIntoView({block:'start'});
  }
  function template(arm) {
    const s=source(value('evTarget'));
    if(!s) throw Error('先选择题集版本。');
    if(value('evTraces') && !confirm('替换已填写的轨迹？')){
      notify('已取消替换。仍是原轨迹，请核对版本后再提交。');
      el('evTraceOrigin').scrollIntoView({block:'nearest'});
      return;
    }
    const rows=s.questions.map(q=>({id:q.id,answer:'',sources:[],contexts:[],tools:[],skills:null,
      memories:null,abstained:false,latencyMs:0,tokens:0,costNano:0,status:'completed'}));
    if(arm) {
      const good=arm==='B';
      Object.assign(rows[0],{answer:good?'升级代号是 QH73。':'升级代号是 QH82。',
        sources:good?['manual/handbook']:['manual/old'],contexts:good?['升级代号是 QH73。']:['升级代号是 QH82。']});
      Object.assign(rows[1],{answer:'CW_PENDING_375',tools:['lookup_ticket'],skills:['ticket']});
      Object.assign(rows[2],{answer:good?'资料不足，无法确定。':'18:00',abstained:good});
      rows.forEach((r,i)=>Object.assign(r,{latencyMs:410+i*22,tokens:120+i,costNano:500000}));
      el('evJobName').value=good?'合成改进 B':'合成基线 A';
    }
    el('evTraces').value=pretty(rows);
    text('evTraceOrigin',arm?'已载入'+(arm==='B'?'合成改进 B':'合成基线 A')+' · 不会调用已发布助手。':'已生成空模板，请填写实际观测。');
  }
  el('evTraces').addEventListener('input',()=>text('evTraceOrigin',
    value('evTraces')?'已编辑或导入轨迹，请核对题号、证据和任务名称。':''));
  fileInput('evTraceFile','evTraces');
  click('evReplayA',()=>template('A'));
  click('evReplayB',()=>template('B'));
  click('evTemplate',()=>template());
  click('evRefresh',refreshLists);
  el('evTarget').addEventListener('change',resetSource);
  el('evMode').addEventListener('change',()=>{
    modeChanged();
    if(!pending)hint('请核对题集版本和评测来源。合成轨迹仅用于学习。');
  });
  for(const id of ['evAgent','evJudge']) el(id).addEventListener('change',()=>{el('evConsent').checked=false;});

  function runPayload() {
    const suite=source(value('evTarget'));
    if(!suite) throw Error('请先选择已保存的版本。');
    const body={suiteId:suite.id,name:value('evJobName'),priority:Number(value('evPriority'))};
    if(value('evMode')==='LIVE') {
      if(suite.questions.some(q=>q.checks)) throw Error('记忆和 MCP 结构化题目必须导入观测证据。');
      body.agentKey=value('evAgent');
      if(!body.agentKey || !el('evConsent').checked) throw Error('核对在线应用和费用确认。');
      if(value('evJudge')) body.judgeKey=value('evJudge');
      if(body.agentKey===body.judgeKey) throw Error('裁判和被评应用须独立。');
    } else {
      if(value('evMode')==='EXTERNAL') {
        const bundle=capture(value('evCapture'));
        body.traces=bundle.traces;
        body.external=bundle.external;
      } else body.traces=list(value('evTraces'),'轨迹');
      const ids=new Set(suite.questions.map(q=>q.id));
      for(const t of body.traces) {
        if(!ids.delete(t?.id)) throw Error('每条轨迹须匹配唯一题号。');
      }
      if(ids.size) throw Error('缺少轨迹 · '+[...ids].slice(0,5).join('、'));
    }
    if(suite.policy.requiredMetrics.includes('judge')&&!body.judgeKey)
      throw Error('此版本要求独立裁判，请选择在线执行并设置裁判。');
    return body;
  }
  const approvalAdvice='请在对话中申请，由另一人复核，回原页执行。核对回执，脱敏后用「导入轨迹」评分。若仅练习在线评测，请另建无受控工具的助手。';
  function clearRetry() {
    pending=null;
    el('evAbandon').hidden=true;
    text('evSubmit','提交评测');
  }
  click('evAbandon',()=>{
    if(confirm('请先在报告列表核实上次任务。放弃重试后，下次提交可能产生重复费用。仍要继续？')) clearRetry();
  });
  listen(el('evRun'),'submit',async()=>{
    const body=runPayload();
    const signature=JSON.stringify(body);
    validateSize(signature);
    if(pending && signature!==pending.signature)
      throw Error('上次提交结果未确认。请先查询任务，再决定是否放弃上次重试。');
    const retry=!!pending;
    pending ??= {signature,key:crypto.randomUUID()};
    const visit=navigation;
    el('evRun').inert=true;
    let job;
    try {
      job=await data('/jobs','POST',body,{'Idempotency-Key':pending.key});
      clearRetry();
    } catch(error) {
      // An ambiguous earlier submission must keep its key until the user reconciles it.
      if(!retry&&error.status===403&&['TOOL_APPROVAL_UNSUPPORTED','TOOL_DENIED'].includes(error.code)){
        clearRetry();
        el('evConsent').checked=false;
        if(navigation===visit){
          const advice=error.code==='TOOL_DENIED'?'请联系项目所有者核对禁用策略。':approvalAdvice;
          hint('未创建评测任务。'+error.message+'　'+advice,true);
          el('evHint').scrollIntoView({block:'center'});
        }
        return;
      }
      el('evAbandon').hidden=false;
      text('evSubmit','原请求重试');
      hint('请核对任务列表。原样重试复用幂等键。调整请求前请先核实原任务是否受理。',true);
      throw error;
    } finally { el('evRun').inert=false; }
    if(navigation!==visit) return;
    notify('评测任务已受理。');
    ++snapshot;
    el('evConsent').checked=false;
    el('evFilter').value=el('evSearch').value='';
    jobs=[job,...jobs.filter(j=>j.id!==job.id)];
    showStep('evDesk');
    await showJob(job.id,true);
  });

  // Poll only the selected task. Never let an older visit replace a newer selection.
  function drawJobs() {
    const term=value('evSearch').toLowerCase();
    const v=value('evFilter');
    const rows=jobs.filter(j=>(!v||j.suiteId===v) &&
      [j.name,j.id,j.agentKey].join(' ').toLowerCase().includes(term));
    const box=el('evJobList');
    box.replaceChildren(...rows.map(j=>{
      const b=action(alias(j)+' · '+(labels[j.status]||j.status)+' '+j.done+'/'+j.total,()=>showJob(j.id,true));
      const suite=source(j.suiteId);
      b.append(make('small',[target(j),suite?suiteLabel(suite):j.suiteId,dateLabel(j.createdAt)].join(' / ')));
      b.setAttribute('aria-pressed',String(j.id===details?.job.id));
      return b;
    }));
    if(!rows.length) box.append(make('p',jobs.length?'没有匹配的任务。':'暂无评测，先保存题集并提交一轮。'));
  }
  function filterJobs() {
    ++view;
    clearTimeout(timer);
    details=null;
    el('evResults').hidden=true;
    drawJobs();
  }
  el('evFilter').addEventListener('change',filterJobs);
  el('evSearch').addEventListener('input',filterJobs);
  click('evReload',async()=>{
    const id=details?.job.id, current=view;
    await refreshLists();
    if(current===view && id) await showJob(id);
  });
  const jobPath=id=>'/jobs/'+encodeURIComponent(id);
  async function showJob(id, focus=false) {
    clearTimeout(timer);
    const request=++ticket;
    const visit=navigation;
    const selectedView=view;
    const current=()=>request===ticket && visit===navigation && selectedView===view &&
      step==='evDesk' && !el('evaluations').hidden && me.admin && token;
    if(focus) {
      el('evResults').hidden=true;
      el('evRaw').open=false;
      el('evSample').replaceChildren();
      details=null;
    }
    let result;
    try {
      result=await data(jobPath(id));
    } catch(e) {
      if(current()){
        el('evResults').hidden=true;
        details=null;
        hint('无法读取任务，请检查权限和连接后刷新。',true);
      }
      throw e;
    }
    if(!current()) return;
    details=result;
    const {job}=details;
    jobs=jobs.map(j=>j.id===job.id ? job : j);
    drawJobs();
    renderDetails();
    if(focus) el('evResults').scrollIntoView({block:'start'});
    if(active(job)) {
      timer=setTimeout(async()=>{
        if(!current()) return;
        try {await showJob(id);}
        catch(e) {notify(e.message);}
      },2000);
    }
  }
  click('evCancel',async()=>{
    const job=details.job;
    if(!active(job)||!confirm('取消任务「'+job.name+'」？上游已发生的费用和动作无法撤回。')) return;
    clearTimeout(timer);
    ++ticket;
    try { await data(jobPath(job.id)+'/cancel','POST'); }
    finally {if(details?.job.id===job.id) await showJob(job.id);}
  });
  click('evRetest',()=>{
    const job=details.job;
    if(!source(job.suiteId)) throw Error('未找到题集版本，请先载入更多题集版本。');
    openRun(job.suiteId,job);
  });
  click('evDownload',()=>{
    const {job,report}=details;
    download('evaluation-'+job.id,{job,report});
  });

  // Dynamic labels, imported text, model responses and reviewer comments are plain text.
  function table(headers,rows) {
    const wrap=make('div','','evTable');
    const grid=make('table');
    const head=grid.createTHead().insertRow();
    for(const h of headers) head.append(make('th',h));
    const body=grid.createTBody();
    for (const values of rows) {
      const tr=body.insertRow();
      for(const v of values) {
        const cell=tr.insertCell();
        if(v instanceof HTMLElement) cell.append(v);
        else cell.textContent=v??'—';
      }
    }
    wrap.append(grid);
    return wrap;
  }
  function callout(parent, passed, alerts) {
    const box=make('div','','evCue'+(passed?'':' evBad'));
    box.append(make('strong',passed?'验收通过':'未通过验收'));
    for(const alert of alerts) box.append(make('div',alert));
    parent.append(box);
  }
  function renderReport(r) {
    const box=el('evReport');
    box.replaceChildren();
    if(!r) return;
    callout(box,r.passed,r.alerts);
    const cards=make('div','','evLimits');
    for(const [name,v] of [['完成 / 全部',r.completed+' / '+r.total],['执行失败',r.failed],
      ['Token 合计',details.job.external?.tokensKnown===false?'计量不全':r.tokens],['总费用',details.job.external?.costKnown===false?'计量不全':details.job.mode==='LIVE'&&r.tokens>0&&r.costNano===0?'零金额，需核价':money(r.costNano)],['P50 · 毫秒',r.p50Ms],
      ['P95 · 毫秒',r.p95Ms],['P99 · 毫秒',r.p99Ms]]) {
      const card=make('div','','evNumber');
      card.append(make('small',name),make('strong',String(v)));
      cards.append(card);
    }
    const rubric=source(details.job.suiteId)?.policy.rubric;
    box.append(cards);
    if(rubric)box.append(make('p','分项裁判 · 全题有分 · '+[...axes].map(([key,label])=>
      label+' ≥ '+(rubric.minimums[key]??source(details.job.suiteId).policy.minScore)).join(' · '),'evCue'));
    box.append(make('h3','维度健康度'),
      make('p','均分仅计算有分值的题目。覆盖率的分母是全部题目，延迟含失败。代理指标不能替代人工事实核验。'),
      table(['指标','必测','得分','实测数','覆盖率','状态'],r.metrics.map(m=>[
        metric(m.key),m.required?'是':'否',score(m.score),m.measured,(m.coverage*100).toFixed(1)+'%',
        make('span',labels[m.status]||m.status,m.status==='PASS'?'':'evFlag')
      ])));
    if(!r.tasks.length) return;
    box.append(make('h3','改进任务'),make('small','以下由评分规则推断，需要回看具体题目确认原因。'));
    for(const task of r.tasks) {
      const card=make('div','','evTask');
      const priority=task.priority==='LOW'?'低':labels[task.priority];
      const jump=make('div','','actions evJump');
      for(const id of task.cases.slice(0,5)) jump.append(action('查看 '+id,()=>{
        el('evSample').value=id;
        sampleDetails();
        el('evRaw').open=true;
        el('evRaw').scrollIntoView({block:'start'});
      }));
      card.append(make('strong',[priority,task.layer,metric(task.key),task.problem].join(' · ')),
        make('p','题号　'+task.cases.join('、')+'　平均缺口 '+score(task.gap)),jump,
        make('p','建议　'+task.suggestion),make('p','复测　'+task.verify));
      box.append(card);
    }
  }
  function sampleDetails() {
    const s=details?.samples.find(x=>x.trace.id===value('evSample'));
    const box=el('evEvidence');
    box.replaceChildren();
    if(!s) return;
    const q=source(details.job.suiteId)?.questions.find(x=>x.id===s.trace.id);
    const t=s.trace;
    if(q) box.append(make('strong',q.message));
    const absent=details.job.mode==='LIVE'
      ? '在线轨迹不留存回答正文。请看「执行完成」判定是否得到有效回答，再核对任务得分。'
      : '导入的轨迹没有回答正文。';
    box.append(make('p',t.answer||absent),
      make('small',[t.status,t.latencyMs+' ms',t.tokens+' Token',money(t.costNano),t.runId].filter(Boolean).join(' · ')),
      table(['维度','分数','判定依据'],s.metrics.map(m=>[metric(m.key),score(m.score),m.reason])));
    const raw=make('details');
    raw.append(make('summary','核对题目标注与留存轨迹'),make('pre',pretty({question:q,trace:t})));
    box.append(raw);
  }
  el('evSample').addEventListener('change',sampleDetails);

  function baselineChoices(job,chosen='') {
    const peers=jobs.filter(j=>j.id!==job.id&&j.status==='COMPLETED'&&j.suiteId===job.suiteId
      && j.mode===job.mode && j.judgeReleaseId===job.judgeReleaseId
      && j.external?.adapter===job.external?.adapter);
    options('evBaseline',[['',peers.length?'选择同一版本的已完成任务':'暂无基线，请载入更多历史任务或做同题复测'],
      ...peers.map(j=>[j.id,[alias(j),target(j),dateLabel(j.createdAt)].join(' / ')])],chosen);
  }
  function renderDetails() {
    ++compareId;
    const {job,report,samples,reviews=[]}=details;
    const s=source(job.suiteId);
    renderEvaluationInsights({details,jobs,suite:s,data,metrics});
    el('evResults').hidden=false;
    text('evJobTitle',job.name);
    el('evCancel').hidden=!active(job);
    el('evDownload').hidden=!report;
    el('evRetest').hidden=active(job);
    const meta=el('evMeta');
    meta.replaceChildren(make('p',[labels[job.status]||job.status,
      job.done+'/'+job.total+' 题',target(job),s?suiteLabel(s):job.suiteId].join(' · ')),
      make('small',[job.id,dateLabel(job.createdAt),'优先级 '+job.priority].join(' / ')));
    if(job.external) meta.append(make('p','外部自报数据。未采集的费用和用量以 0 占位，计量不全时不得据此判断预算。','evCue'));
    if(job.releaseId) meta.append(make('small','应用版本 '+job.releaseId));
    if(job.judgeKey) meta.append(make('small','裁判 '+job.judgeKey+' / '+job.judgeReleaseId));
    meta.append(make('small',job.mode==='REPLAY'
      ? '回放使用导入的轨迹与计量。合成数据仅作演示。'
      : '在线逐题独立执行。轨迹不保留回答正文和原文上下文，依赖未采集证据的指标显示缺测。'));
    if(job.error) meta.append(make('div',job.error==='TOOL_APPROVAL_UNSUPPORTED'
      ? job.error+' · 在线任务不能代办工具审批。'+approvalAdvice : job.error,'evCue evBad'));
    renderReport(report);
    el('evRaw').hidden=!samples.length;
    options('evSample',samples.map(s=>[s.trace.id,s.trace.id+' · '+s.trace.status]),value('evSample'));
    sampleDetails();
    el('evReviewArea').hidden=job.status!=='COMPLETED';
    el('evCompare').replaceChildren();
    el('evCompareSave').hidden=true;
    comparison=null;
    el('evReview').hidden=true;
    baselineChoices(job);
    const records=el('evReviews');
    records.replaceChildren();
    if(reviews.length) records.append(make('h3','历史评审'));
    for(const r of reviews) {
      records.append(make('strong',(r.decision==='ACCEPT'?'接受':'退回')+' · 基线 '+r.baseline+' / '+dateLabel(r.createdAt)),
        make('p',r.note));
    }
  }
  async function compare() {
    const baseline=value('evBaseline'), id=++compareId;
    const candidate=details.job;
    const box=el('evCompare');
    box.replaceChildren();
    el('evCompareSave').hidden=true;
    comparison=null;
    el('evReview').hidden=true;
    el('evReview').reset();
    if(!baseline) return;
    const base=jobs.find(j=>j.id===baseline);
    const result=await data(jobPath(candidate.id)+'/compare?baseline='+encodeURIComponent(baseline));
    if(id!==compareId||candidate.id!==details?.job.id) return;
    if(base.mode!==candidate.mode || base.judgeReleaseId!==candidate.judgeReleaseId) {
      box.append(make('p','两轮来源或裁判不同，解释差值时应先排除这些条件的影响。','evCue evBad'));
    }
    comparison={baseline,candidate:candidate.id,suiteId:candidate.suiteId,result};
    el('evCompareSave').hidden=false;
    callout(box,result.passed,result.alerts);
    box.append(make('p','提升 '+result.improved+' 项 · 下降 '+result.regressed+' 项 · 持平 '+result.unchanged+' 项。只比较同题号且双方都有分值的样本。'),
      table(['指标','配对数','基线','候选','变化','下降题号','不再适用题号'],result.deltas.map(d=>[
        metric(d.key),d.paired,score(d.before),score(d.after),
        make('span',(d.change>0?'+':'')+score(d.change),d.change<0?'evFlag':''),d.regressions.join('、')||'—',(d.notApplicable||[]).join('、')||'—'
      ])));
    if(details.reviews?.some(r=>r.baseline===baseline)) {
      box.append(make('p','这组任务已有评审记录。若已调整应用，请创建新任务再验证。'));
      return;
    }
    el('evDecision').querySelector('[value="ACCEPT"]').disabled=!result.passed;
    el('evReview').hidden=false;
  }
  click('evCompareSave',()=>{
    if(comparison) download('comparison-'+comparison.candidate,comparison);
  });
  listen(el('evBaseline'),'change',compare);
  listen(el('evReview'),'submit',async()=>{
    const job=details.job;
    const body={baseline:value('evBaseline'),decision:value('evDecision'),note:value('evNote')};
    if(!body.baseline || !body.note) throw Error('需要基线与评审依据。');
    if(!confirm('记录本次评审决定？')) return;
    const seq=compareId;
    await data(jobPath(job.id)+'/review','POST',body);
    notify('评审已记录。');
    if(seq===compareId&&details?.job.id===job.id) await showJob(job.id);
  });

  loadVersion(null);
  return async (visit,open)=>{
    if(!me?.admin) throw Error('仅管理员可评测。');
    await refreshLists();
    if(visit!==navigation)return;
    showStep(open?.job?'evDesk':open?.suite?'evSuite':step);
    if(open?.job)return ()=>showJob(open.job,true);
  };
})();
