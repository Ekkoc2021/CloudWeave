'use strict';

// Local, read-only experiments. Scores and labels never reach an API or browser storage.
(() => {
  const lab=el('evLab');
  if(!lab) return;
  const base='/admin/evaluations';
  const read=route=>api(base+route);
  const guard=(ok,msg)=>{if(!ok) throw Error(msg);};
  const label=(name,child)=>group('label','',name,child);
  const stack=(...nodes)=>group('div','stack',...nodes);
  const grid=(...nodes)=>group('div','grid',...nodes);
  const actions=(...nodes)=>group('div','actions',...nodes);
  const note=t=>make('p',t);
  const pretty=v=>JSON.stringify(v,null,2);
  const mean=x=>x.length ? x.reduce((a,b)=>a+b,0)/x.length : null;
  const display=x=>x==null?'不可计算':String(+x.toFixed(4));
  const normalize=v=>v.normalize('NFKC').toLowerCase().replace(/[\s\p{P}\p{Cf}]/gu,'');
  function group(tag,style,...children) {
    const node=make(tag,'',style);
    node.append(...children);
    return node;
  }
  function control(id,tag='select',options={}) {
    return Object.assign(make(tag),{id,...options});
  }
  function button(id,title,handler,style) {
    return Object.assign(action(title,handler,style),{id});
  }
  function number(id,title,start,min=0,max=1) {
    return label(title,control(id,'input',{type:'number',step:'any',min,max,value:start,required:true}));
  }
  function decimal(id) {
    const n=el(id);
    guard(n.checkValidity(),'请检查阈值区间。');
    return n.valueAsNumber;
  }
  function panel(id,title,...nodes) {
    const area=group('div','panel stack',make('h2',title),...nodes);
    area.id=id;
    return area;
  }
  function output(id) {
    const box=stack();
    box.id=id;
    box.setAttribute('aria-live','polite');
    return box;
  }
  function table(headers,rows) {
    const t=make('table');
    const titles=t.createTHead().insertRow();
    headers.forEach(h=>titles.append(make('th',h)));
    const body=t.createTBody();
    rows.forEach(row=>{
      const tr=body.insertRow();
      row.forEach(cell=>tr.insertCell().textContent=cell);
    });
    return group('div','evTable',t);
  }
  function download(id,payload) {
    const body=pretty(payload);
    guard(new Blob([body]).size<=1024*1024,'文件超过 1 MiB，请分批操作。');
    const a=make('a');
    const url=URL.createObjectURL(new Blob([body],{type:'application/json'}));
    a.href=url;
    a.download='cloudweave-'+id+'.json';
    a.click();
    setTimeout(()=>URL.revokeObjectURL(url),2000);
  }

  // Deterministic fixtures use explicit, precomputed scores. No model or tool is called.
  function fixtures() {
    const rows=[
      ['升级代号？','QH73'],['工单状态？','等待确认'],['报障入口？','服务台'],['是否派单？','未派单'],
      ['转派条件？','主管复核'],['费用归属？','受理组'],['如何回访？','在线回访'],['是否已完工？','待查证']
    ];
    const sheets=['dev','test'].map((id,i)=>({
      id,key:id,name:i?'留出题 · 合成':'开发题 · 合成',revision:1,
      questions:rows.slice(4*i,4*i+4).map(([message,reference],j)=>({
        id:id+(j+1),message,reference,expected:[reference],abstain:false,inputs:{},
        forbidden:[],sources:[],tools:[],skills:[],memories:[]
      }))
    }));
    function run(i,key,name,task,judge=[]) {
      const s=sheets[i];
      const job={id:key,suiteId:s.id,name,mode:'DEMO',status:'COMPLETED',judgeReleaseId:'demo'};
      const samples=s.questions.map((q,n)=>({
        trace:{id:q.id,answer:(task[n]?q.reference:'尚不确定')+'。',status:'completed'},
        metrics:[{key:'task',score:task[n]},{key:'judge',score:judge.length?judge[n]/5:null}]
      }));
      return {job,samples};
    }
    const items=[
      run(0,'da','原版 A',[1,1,0,0],[5,4,3,1]),
      run(0,'da2','原版 A 复评',[1,1,0,0],[5,4,1,1]),
      run(0,'db','候选 B',[1,1,1,1],[5,4,5,5]),
      run(0,'dc','候选 C',[1,0,1,1],[5,2,4,4]),
      run(1,'ta','留出 A',[1,1,0,1]),run(1,'tb','留出 B',[1,0,0,1])
    ];
    return {sheets,items};
  }

  const demo=fixtures();
  let synthetic=true, suites=[], jobs=[], historyCount=0, scope=0;
  const sheet=id=>suites.find(s=>s.id===id);
  const current=()=>sheet(value('xlSuite'));
  const tag=job=>job.name+' · '+job.id.slice(0,8)+' / '+(job.agentKey||job.mode);
  const sheetOptions=()=>suites.map(s=>[s.id,s.name+' · '+s.key+' @'+s.revision]);
  const candidates=id=>jobs.filter(j=>j.suiteId===id && j.status==='COMPLETED');
  function fill(id,rows,choice) {
    optionList(id,rows,rows.some(([k])=>k===choice)?choice:null);
  }
  async function samples(s,id) {
    guard(s && candidates(s.id).some(j=>j.id===id),'请选择该版本下已完成的任务。');
    const item=synthetic ? demo.items.find(d=>d.job.id===id) : await read('/jobs/'+encodeURIComponent(id));
    const index=new Map(item.samples.map(r=>[r.trace.id,r]));
    guard(item.job.id===id && item.job.suiteId===s.id && item.job.status==='COMPLETED' &&
      index.size===item.samples.length && index.size===s.questions.length &&
      s.questions.every(q=>index.has(q.id)),'批次与题集不匹配或缺少题目。');
    return {job:item.job,index};
  }
  async function loadData(local,more=false) {
    const seq=++scope;
    const version=more?value('xlSuite'):null;
    let nextSuites,nextJobs;
    if(local) {
      nextSuites=demo.sheets;
      nextJobs=demo.items.map(d=>d.job);
    } else {
      guard(me?.admin,'仅当前项目管理员可以读取题集。');
      [nextSuites,nextJobs]=await Promise.all([
        read('/suites?offset='+(more?suites.length:0)),read('/jobs?offset='+(more?historyCount:0))
      ]);
    }
    if(seq!==scope) return;
    synthetic=local;
    const union=(a,b)=>[...new Map([...(more?a:[]),...b].map(item=>[item.id,item])).values()];
    suites=union(suites,nextSuites);
    jobs=union(jobs,nextJobs);
    historyCount=jobs.length;
    fill('xlSuite',sheetOptions(),version);
    el('xlMore').hidden=local || nextSuites.length<50 && nextJobs.length<100;
    text('xlSource',(local?'内置教学数据':'当前项目 · 本人数据')+' / '+suites.length+
      ' 个题集版本 · '+jobs.length+' 个批次。仅显示可选的已完成任务。更换数据将清空本页未保存的标注。');
    reset();
  }

  // Depth adds a constraint. Breadth changes the scenario. Nothing is enrolled without review.
  const modes=[
    ['depth','加约束','先给结论，再用一句话说明依据。'],
    ['steps','加步骤','先区分已知事实和缺少的信息，再回答。'],
    ['scene','换场景','站在新入职客服的角度解释。']
  ];
  let variants=[];
  function clearVariants() {
    variants=[];
    el('xlVariants').replaceChildren();
    el('xlCandidateActions').hidden=true;
  }
  function generate() {
    const s=current();
    guard(s,'需要一份种子题集。');
    const chosen=modes.filter(([k])=>el('xlMode'+k).checked);
    guard(chosen.length,'请至少选择一种制题方式。');
    const ids=new Set(s.questions.map(q=>q.id));
    const seen=new Set(s.questions.map(q=>normalize(q.message)));
    const rows=[];
    let skipped=0;
    for(const q of s.questions) for(const [k,title,rule] of chosen) {
      const id=q.id+'.v37-'+k;
      const message=q.message+' '+(k==='scene'?value('xlScene'):rule);
      if(!value('xlScene') && k==='scene') throw Error('请填写场景说明。');
      if(id.length>64 || ids.has(id) || message.length>2000 || seen.has(normalize(message)) ||
          rows.length>=100 || /\.v37-(depth|steps|scene)$/.test(q.id)) {skipped++;continue;}
      seen.add(normalize(message));
      ids.add(id);
      rows.push({q,id,title,message});
    }
    clearVariants();
    const out=el('xlVariants');
    out.append(note('保留 '+rows.length+' 题。去重、超长、已生成变体或超出 100 题上限共略过 '+skipped+' 题。'));
    for(const {q,id,title,message} of rows) {
      const approve=make('input');
      approve.type='checkbox';
      const prompt=Object.assign(make('textarea'),{rows:2,value:message,maxLength:2000});
      prompt.oninput=()=>approve.checked=false;
      const ref=q.abstain?'应拒答':q.expected.join('、')||q.reference;
      out.append(group('div','evTask',make('strong',title+' · '+q.id+' → '+id),
        label('候选文本',prompt),note('沿用的答案要求　'+ref),
        group('details','',make('summary','查看原题全部标注'),make('pre',pretty(q))),
        group('label','',approve,'已核对意图、答案、来源和权限，保留本题')));
      variants.push({approve,prompt,q,id});
    }
    el('xlCandidateActions').hidden=!variants.length;
  }
  function approved() {
    const seeds=current().questions;
    const seen=new Set(seeds.map(q=>normalize(q.message)));
    const rows=variants.filter(r=>r.approve.checked).map(({prompt,q,id})=>{
      const key=normalize(prompt.value);
      guard(key && !seen.has(key) && prompt.value.length<=2000,'已选变体中存在空白、重复或超长问题。');
      seen.add(key);
      return {...q,id,message:prompt.value.trim()};
    });
    guard(rows.length,'请先逐题核对并勾选。');
    guard(new Blob([pretty(rows)]).size<=1024*1024,'内容超过 1 MiB，请拆分题集。');
    return rows;
  }
  function transfer() {
    const rows=approved();
    if(!confirm('准备新题集导入区。请在题集页核对后自行替换题目并保存。')) return;
    el('evNew').click();
    if(value('evSuiteVersion')||value('evKey')||value('evName')||value('evMessage')||value('evQuestionJson'))
      throw Error('原编辑内容仍保留。请下载变体再导入。');
    document.querySelector('[data-step="evSuite"]').click();
    el('evQuestionJson').value=pretty(rows);
    el('evQuestionJson').closest('details').open=true;
    el('evQuestionJson').scrollIntoView({block:'center'});
    notify('已放入导入区。核对后点击“替换题目”，补齐标识与验收门槛。');
  }

  // Midranks prevent tied labels from acquiring a spurious ordering.
  function ranks(xs) {
    const sorted=xs.slice().sort((a,b)=>a-b);
    return xs.map(x=>(sorted.indexOf(x)+sorted.lastIndexOf(x))/2+1);
  }
  function correlation(xs,ys) {
    const a=mean(xs), b=mean(ys);
    const xx=xs.map(x=>x-a), yy=ys.map(y=>y-b);
    const dot=(x,y)=>x.reduce((n,v,i)=>n+v*y[i],0);
    const scale=Math.sqrt(dot(xx,xx)*dot(yy,yy));
    return scale?Math.max(-1,Math.min(1,dot(xx,yy)/scale)):null;
  }
  function stats(pairs) {
    const x=pairs.map(p=>p.gold), y=pairs.map(p=>p.pred);
    return {n:pairs.length,pearson:correlation(x,y),spearman:correlation(ranks(x),ranks(y)),
      mae:mean(x.map((v,i)=>Math.abs(v-y[i]))),bias:mean(x.map((v,i)=>y[i]-v))};
  }
  const metric=(sample,key)=>sample.metrics.find(m=>m.key===key)?.score;
  function grade(row) {
    const x=metric(row,'judge');
    if(row.trace.status!=='completed' || !row.trace.answer?.trim() || !Number.isFinite(x)) return null;
    const n=x*5;
    return Number.isInteger(n)&&n>=1&&n<=5?n:null;
  }
  let blind=null, calibration=null, calVersion=0;
  function clearCalibration() {
    ++calVersion;
    el('xlCalResult').replaceChildren();
    el('xlCalSave').hidden=true;
    calibration=null;
  }
  function clearGold() {
    clearCalibration();
    blind=null;
    el('xlGold').replaceChildren();
    el('xlScore').hidden=true;
  }
  async function withAnswers(s,id,seq) {
    const result=await samples(s,id);
    if(result.job.mode!=='LIVE') return result;
    // Batch in groups of four. A denied or stale snapshot must not become a blank matching pair.
    const rows=[...result.index.values()].filter(r=>r.trace.status==='completed');
    for(let i=0;i<rows.length;i+=4) {
      guard(seq===calVersion,'读取已取消。');
      await Promise.all(rows.slice(i,i+4).map(async row=>{
        const runId=row.trace.runId;
        guard(runId,'轨迹缺少运行标识。');
        const run=await api('/v1/runs/'+encodeURIComponent(runId));
        guard(run.status==='completed' && run.runId===runId && run.releaseId===result.job.releaseId &&
          typeof run.answer==='string' && run.answer.trim(),'运行版本、回答或读取权限已变化。');
        row.trace.answer=run.answer;
      }));
    }
    return result;
  }
  async function blindQuestions() {
    clearGold();
    const seq=calVersion;
    const s=current();
    const first=await withAnswers(s,value('xlJudge'),seq);
    if(seq!==calVersion) return;
    guard([...first.index.values()].some(r=>grade(r)!=null),'该批次没有有效的独立裁判分，请选择含裁判的在线批次。');
    const box=el('xlGold');
    const choices=new Map();
    for(const [i,q] of s.questions.entries()) {
      const input=control('xlLabel'+i);
      const options=[new Option('暂不标注',''),...[1,2,3,4,5].map(g=>new Option(g+' 分',g))];
      input.replaceChildren(...options);
      if(synthetic && first.job.id.startsWith('da')) input.value=[5,4,2,1][i];
      input.onchange=clearCalibration;
      choices.set(q.id,input);
      const ref=q.abstain?'应拒答':q.reference||q.expected.join('、');
      box.append(group('div','evTask',make('strong',q.id+' · '+q.message),
        note('参考　'+ref),note('回答　'+(first.index.get(q.id).trace.answer||'缺失')),
        label('人工金标',input)));
    }
    blind={first,choices};
    el('xlScore').hidden=false;
  }
  async function calibrate() {
    guard(blind,'先读取盲评题目。');
    clearCalibration();
    const s=current(), seq=calVersion;
    const {first,choices}=blind;
    if(!synthetic) {
      const verified=await withAnswers(s,first.job.id,seq);
      guard(s.questions.every(q=>verified.index.get(q.id).trace.answer===first.index.get(q.id).trace.answer),
        '原回答已变化，请重新进行盲评。');
    }
    const ids=[...el('xlRepeat').selectedOptions].map(o=>o.value);
    guard(ids.length<=4 && !ids.includes(first.job.id),'最多选 4 个其他复评批次。');
    const runs=[];
    for(const id of ids) runs.push(await withAnswers(s,id,seq));
    if(seq!==calVersion) return;
    guard(runs.every(r=>r.job.mode===first.job.mode && r.job.external?.adapter===first.job.external?.adapter),
      '不同采集模式或适配器不能混合评分。');
    const rows=[];
    let absent=0, changed=0, missing=0;
    for(const q of s.questions) {
      const gold=Number(choices.get(q.id).value);
      if(!gold) {absent++;continue;}
      const original=first.index.get(q.id);
      const others=runs.map(r=>r.index.get(q.id));
      if(others.some(row=>row.trace.answer!==original.trace.answer)) {changed++;continue;}
      const y=[original,...others].map(grade);
      if(y.some(x=>x==null)) {missing++;continue;}
      const pred=mean(y);
      const variance=y.length>1?mean(y.map(x=>(x-pred)**2)):null;
      rows.push({id:q.id,gold,ratings:y,pred,variance});
    }
    const baseline=stats(rows.map(r=>({...r,pred:r.ratings[0]})));
    const ensemble=stats(rows);
    const coverage=rows.length/s.questions.length;
    const peak=runs.length&&rows.length?Math.max(...rows.map(r=>r.variance)):null;
    const threshold={rho:decimal('xlRho'),error:decimal('xlMae'),coverage:decimal('xlCoverage'),
      variance:decimal('xlVariance'),minCases:decimal('xlMin')};
    guard(Number.isInteger(threshold.minCases),'最少配对题数需要整数。');
    const alerts=[];
    if(coverage<threshold.coverage || rows.length<threshold.minCases) alerts.push('有效配对不足');
    if(ensemble.spearman==null || ensemble.spearman<threshold.rho) alerts.push('秩相关不足或无法计算');
    if(ensemble.mae==null||ensemble.mae>threshold.error) alerts.push('绝对误差超限或缺测');
    if(peak==null||peak>threshold.variance) alerts.push('复评分歧超限或缺测');
    const idsUsed=[first.job,...runs.map(r=>r.job)];
    const judges=new Set(idsUsed.map(j=>j.judgeReleaseId));
    calibration={synthetic,suiteId:s.id,batches:idsUsed.map(j=>j.id),judgeVersions:[...judges],
      baseline,ensemble,peak,coverage,absent,changed,missing,threshold,alerts,rows};
    const box=el('xlCalResult');
    const summary=(title,r)=>[title,r.n,display(r.pearson),display(r.spearman),display(r.mae),display(r.bias)];
    box.append(make('div',alerts.length?'需复核 · '+alerts.join('、'):'达到本地实验阈值，仍需业务抽检。','evCue'+(alerts.length?' evBad':'')),
      note('有效 '+rows.length+'/'+s.questions.length+' · 未标 '+absent+' · 答案改变 '+changed+
        ' · 评分缺失 '+missing+' · 最大题内方差 '+display(peak)),
      note(judges.size>1?'不同裁判版本混合，方差反映裁判间分歧。':'同一裁判版本。仅一次评分时不能判断稳定性。'),
      table(['评分方案','配对题','Pearson','Spearman','MAE','平均偏差'],[summary('首批',baseline),summary('均分',ensemble)]),
      table(['题号','金标','各次评分','均分','题内方差'],rows.map(r=>[r.id,r.gold,r.ratings.join(' / '),display(r.pred),display(r.variance)])));
    el('xlCalSave').hidden=false;
  }

  // Lock the winner before fetching the holdout answers. Do not derive a release action.
  let frozen=null, experiment=null, planVersion=0;
  function clearOutcome() {
    ++planVersion;
    experiment=null;
    el('xlOutcome').replaceChildren();
    el('xlPlanSave').hidden=true;
  }
  function clearPlan() {
    clearOutcome();
    frozen=null;
    el('xlRank').replaceChildren();
    el('xlHoldout').hidden=true;
    el('xlIndependent').checked=false;
  }
  function arm(batch,ids) {
    guard(batch,'未找到评测批次。');
    const scores=ids.map(id=>metric(batch.index.get(id),'task'));
    guard(scores.every(v=>Number.isFinite(v)&&v>=0&&v<=1),'任务达成评分不全，不能用部分题目选优。');
    const j=batch.job;
    return {id:j.id,agent:j.agentKey,release:j.releaseId,mode:j.mode,adapter:j.external?.adapter??null,judge:j.judgeReleaseId,
      n:ids.length,score:mean(scores),scores};
  }
  function comparable(x,y) {
    guard(x.mode===y.mode && x.adapter===y.adapter && x.judge===y.judge,'采集模式或裁判版本不同，请控制变量。');
  }
  function matchRelease(a,b) {
    comparable(a,b);
    guard(a.mode!=='LIVE'||(a.release && a.agent===b.agent && a.release===b.release),
      '开发与留出批次的应用版本不一致。');
  }
  function checkSplit(a,b) {
    guard(a && b && a.id!==b.id,'开发与留出必须是两份独立题集。');
    const family=q=>q.id.replace(/(?:\.v37-(?:depth|steps|scene))+$/,'').toLowerCase();
    const names=new Set(a.questions.map(family));
    const prompts=new Set(a.questions.map(q=>normalize(q.message)));
    guard(!b.questions.some(q=>names.has(family(q))||prompts.has(normalize(q.message))),
      '开发集与留出集存在同源题号或重复题面，请重新分组。');
  }
  async function rankCandidates() {
    clearPlan();
    const seq=planVersion;
    const dev=current(), hold=sheet(value('xlTest'));
    checkSplit(dev,hold);
    const selected=[value('xlBase'),value('xlB'),value('xlC')].filter(Boolean);
    guard(new Set(selected).size===selected.length && selected.length>=2,'开发基线与候选批次必须各不相同。');
    const minGain=decimal('xlGain'), floor=decimal('xlFloor');
    const ids=dev.questions.map(q=>q.id);
    const runs=await Promise.all(selected.map(id=>samples(dev,id)));
    if(seq!==planVersion) return;
    const [baseline,...arms]=runs.map(r=>arm(r,ids));
    for(const r of arms) comparable(baseline,r);
    const sorted=arms.slice().sort((x,y)=>y.score-x.score);
    const top=sorted[0];
    const heading=id=>tag(runs.find(r=>r.job.id===id).job);
    const ranking=el('xlRank');
    ranking.append(table(['开发批次','题数','任务达成','对基线变化'],
      [baseline,...arms].map(r=>[heading(r.id),r.n,display(r.score),display(r.score-baseline.score)])));
    if(top.score<=baseline.score || top.score-baseline.score+1e-12<minGain || top.score===sorted[1]?.score) {
      ranking.append(note('开发集没有唯一且满足提升门槛的候选。留出答案保持未读。'));
      return;
    }
    const winner=heading(top.id);
    frozen={synthetic,dev:dev.id,hold:hold.id,ids,baseline,arms,selected:top.id,minGain,floor};
    ranking.append(make('div','锁定 '+winner+'。请匹配相同方案的留出批次，再读取留出结果。','evCue'));
    el('xlHoldout').hidden=false;
  }
  async function validateHoldout() {
    guard(frozen,'请先锁定开发集候选。');
    clearOutcome();
    const seq=planVersion;
    guard(el('xlIndependent').checked,'请先确认留出数据独立、版本一致。');
    const a=value('xlTestBase'),b=value('xlTestCandidate');
    guard(a&&b&&a!==b,'留出基线和候选必须是两个不同的任务。');
    const hold=sheet(frozen.hold);
    const runs=await Promise.all([samples(hold,a),samples(hold,b)]);
    if(seq!==planVersion) return;
    const ids=hold.questions.map(q=>q.id);
    const [before,after]=runs.map(r=>arm(r,ids));
    matchRelease(frozen.baseline,before);
    matchRelease(frozen.arms.find(r=>r.id===frozen.selected),after);
    const delta=after.score-before.score;
    const perCase=ids.map((id,i)=>({id,before:before.scores[i],after:after.scores[i]}));
    const alerts=[];
    if(delta<=0 || delta+1e-12<frozen.minGain) alerts.push('留出提升不足');
    if(after.score<frozen.floor) alerts.push('留出质量低于门槛');
    if(perCase.some(r=>r.after<r.before)) alerts.push('存在逐题回退');
    experiment={...frozen,before,after,delta,perCase,alerts};
    el('xlOutcome').append(
      make('div',alerts.length?'暂停推荐 · '+alerts.join('、'):'可进入完整门禁复核，未发布任何变更。','evCue'+(alerts.length?' evBad':'')),
      note('留出基线 '+display(before.score)+' · 候选 '+display(after.score)+' · 变化 '+display(delta)),
      table(['留出题号','原版','候选','变化'],perCase.map(r=>[r.id,display(r.before),display(r.after),display(r.after-r.before)])));
    el('xlPlanSave').hidden=false;
  }

  function resetTrials() {
    clearPlan();
    const options=candidates(value('xlTest')).map(j=>[j.id,tag(j)]);
    fill('xlTestBase',options,synthetic?'ta':'');
    fill('xlTestCandidate',options,synthetic?'tb':'');
  }
  function resetRepeats() {
    clearGold();
    const id=value('xlJudge');
    const peers=candidates(value('xlSuite')).filter(j=>j.id!==id && (j.judgeKey||synthetic));
    fill('xlRepeat',peers.map(j=>[j.id,tag(j)]),synthetic?'da2':null);
  }
  function reset() {
    clearVariants();
    const id=value('xlSuite');
    const dev=candidates(id);
    const options=dev.map(j=>[j.id,tag(j)]);
    fill('xlJudge',dev.filter(j=>j.judgeKey||synthetic).map(j=>[j.id,tag(j)]),synthetic?'da':'');
    resetRepeats();
    fill('xlBase',options,synthetic?'da':'');
    fill('xlB',options,synthetic?'db':'');
    fill('xlC',[['','仅一个候选'],...options],synthetic?'dc':'');
    fill('xlTest',sheetOptions().filter(([key])=>key!==id),synthetic?'test':'');
    resetTrials();
  }

  const checks=modes.map(([key,name])=>group('label','',control('xlMode'+key,'input',{type:'checkbox',checked:true}),name));
  lab.append(
    panel('xlOrigin','评测实验室',
      note('初始为合成教学数据。选择读取项目后，浏览器仅请求当前管理员获准查看的题集、批次和必要的运行回答。不会启动模型。'),
      actions(button('xlDemo','教学数据',()=>loadData(true)),button('xlLive','读取本项目',()=>loadData(false),'primary'),
        button('xlMore','读取下一页',()=>loadData(false,true))),
      output('xlSource'),label('种子题集 · 校准题集 · 提示词开发集',control('xlSuite'))),
    panel('xlEvolve','一　扩充题目',
      note('以规则添加约束、推理步骤或场景。标注沿用种子题，可能已不再适用。逐题复核后才可导出。'),
      group('div','evLimits',...checks),
      label('场景补充',control('xlScene','input',{maxLength:180,value:modes[2][2]})),
      actions(button('xlGenerate','预览候选题',generate)),
      output('xlVariants'),
      Object.assign(actions(button('xlQuestionSave','下载已核对的题目',()=>download('variants',approved())),
        button('xlTransfer','带入新题集导入区',transfer,'primary')),{id:'xlCandidateActions',hidden:true})),
    panel('xlJudgeArea','二　裁判与人工金标',
      note('先独立阅读答案并给 1–5 分。教学模式预填示范金标，真实批次须自行打分。只合并同题且回答全文相同的有效评分。'),
      grid(label('首个裁判批次',control('xlJudge')),label('其他复评批次 · 可多选，最多 4 个',
        control('xlRepeat','select',{multiple:true,size:4}))),
      note('只列出使用独立裁判的完成批次。在线回答会按权限重新读取。更换任务或离开实验室会清空金标。离开时项目数据也会清空，请先导出。'),
      actions(button('xlBlind','读取盲评题目',blindQuestions)),
      output('xlGold'),
      group('div','evLimits',number('xlMin','最少配对题',3,2,100),number('xlRho','最低秩相关',.8,-1,1),
        number('xlMae','最大绝对误差均值',.5,0,4),number('xlVariance','最大题内方差',.5,0,4),
        number('xlCoverage','最低覆盖率',.8)),
      actions(button('xlScore','计算一致性',calibrate,'primary'),
        button('xlCalSave','导出校准数据',()=>download('calibration',calibration))),
      output('xlCalResult')),
    panel('xlOptimizer','三　提示词候选的独立留出验证',
      note('先把原版与已修改提示词的版本分别跑完开发题和留出题。只按开发题的任务达成均分选优。同分或无提升时停止。实验室不改写提示词，不发布应用。'),
      grid(label('开发基线',control('xlBase')),label('候选 B',control('xlB')),label('候选 C · 可选',control('xlC')),
        label('独立留出题集版本',control('xlTest'))),
      grid(number('xlGain','最小提升幅度 · 开发与留出',.05),number('xlFloor','最低留出均分',.8)),
      actions(button('xlLock','锁定开发集优胜方案',rankCandidates)),
      output('xlRank'),
      Object.assign(stack(
        grid(label('留出基线',control('xlTestBase')),label('胜出方案的留出批次',control('xlTestCandidate'))),
        group('label','',control('xlIndependent','input',{type:'checkbox'}),
          '已确认原版与候选分别同源、只变提示词、两组题目按业务族独立且未用留出题调参。回放来源需人工核实。'),
        actions(button('xlValidate','验证留出效果',validateHoldout,'primary'),
          button('xlPlanSave','导出实验报告',()=>download('holdout',experiment))),
        output('xlOutcome'),
        note('这里仅比较任务达成，不能替代服务端多维度门禁与人工评审。看过留出结果后继续调参，要换一份新的留出题。')
      ),{id:'xlHoldout',hidden:true}))
  );

  el('xlSuite').onchange=reset;
  el('xlTest').onchange=resetTrials;
  el('xlJudge').onchange=resetRepeats;
  for(const [key] of modes) el('xlMode'+key).onchange=clearVariants;
  el('xlScene').oninput=clearVariants;
  for(const key of ['xlRepeat','xlMin','xlRho','xlMae','xlCoverage','xlVariance'])
    el(key).oninput=clearCalibration;
  for(const key of ['xlBase','xlB','xlC','xlGain','xlFloor']) el(key).oninput=clearPlan;
  for(const key of ['xlTestBase','xlTestCandidate']) el(key).oninput=()=>{
    el('xlIndependent').checked=false;
    clearOutcome();
  };
  el('xlIndependent').onchange=clearOutcome;
  const observer=new MutationObserver(()=>{
    if(lab.hidden || el('evaluations').hidden) {
      ++scope;
      if(!synthetic) loadData(true);
      else {
        clearGold();
        clearPlan();
      }
    }
  });
  for(const section of [lab,el('evaluations')]) observer.observe(section,{attributes:true,attributeFilter:['hidden']});
  loadData(true);
})();
