'use strict';

const opsPath='/admin/governance';
const opsFields=[
 ['qps','每秒入口上限',1,10000],['rpm','每分钟入口上限',1,600000],
 ['concurrent','在途请求上限',1,10000],['tpm','滚动一分钟 Token',1,1000000000],
 ['dailyCents','UTC 日限额（分）',0,100000000],['maxSteps','每轮最大步骤',1,10],
 ['consecutiveFailLimit','连续可恢复失败上限',1,30],['idleSeconds','静默超时（秒）',0,90],
 ['sessionMinutes','会话续写期限（分钟）',0,43200],['minAnswerChars','最短答复（字符）',0,256],
 ['lowOutputTokens','连续三次工具决策低于此 Token',0,4096],['alertPercent','费用及 TPM 预警（%）',1,100],['p99Ms','P99 告警（ms）',1,120000]
];
let opsHead=0, opsRequest=0, statementData;
function opsInput(name,label,type,min,max){
 const wrap=make('label',label), input=make('input');
 Object.assign(input,{type,required:true});
 if(name)input.id='ops-'+name;
 if(type==='number')Object.assign(input,{min,max});
 wrap.append(input);
 return wrap;
}
for(const [key,label,min,max] of opsFields)el('opsFields').append(opsInput(key,label,'number',min,max));
const basisText={NONE:'未调用',RESERVED:'预留',ESTIMATED:'估算',REPORTED:'模型回执'};
function money(n){return '¥'+(n/1e9).toFixed(9).replace(/0{1,7}$/,'');}
function rateRow(name='',rate={}){
 const row=make('div','','opsRate');
 row.append(opsInput('','供应商 / 模型','text'),opsInput('','输入单价','number',.001,10000),
   opsInput('','输出单价','number',0,10000),action('移除',()=>row.remove()));
 const [key,input,output]=row.querySelectorAll('input');
 key.value=name;key.placeholder='chat/模型名称';key.setAttribute('list','opsModels');
 input.step=output.step='0.001';
 if(rate.input!=null){input.value=rate.input/1000;output.value=rate.output/1000;}
 el('opsPrices').append(row);
}
function displayRules(c){
 for(const [k] of opsFields)el('ops-'+k).value=c[k];
 el('opsMode').value=c.windowMode||'';
 el('opsCheaper').checked=c.allowDowngrade;
 el('opsPrices').replaceChildren();
 for(const [key,rate] of Object.entries(c.prices))rateRow(key,rate);
}
function opsTable(id,columns,rows){
 const target=el(id);
 if(!rows.length){target.replaceChildren(make('small','这个时间段还没有记录'));return;}
 const table=make('table'),head=table.createTHead().insertRow(),body=table.createTBody();
 for(const label of columns)head.append(make('th',label));
 for(const values of rows){
   const tr=body.insertRow();
   for(const v of values)tr.insertCell().textContent=v??'—';
 }
 target.replaceChildren(table);
}
function slowBillingRow(row) {
 const ms = us => us == null ? null : (us/1000).toFixed(3);
 const phase = {reserve:'预留',settle:'结算'}[row.peak_phase] ?? '—';
 return [row.id,row.queue_ms,row.execution_ms,phase,ms(row.billing_us),
         ms(row.peak_lock_us),ms(row.peak_server_us),ms(row.peak_finish_us),ms(row.acquire_us)];
}
listen(el('opsSlowLoad'),'click',async()=>{
 const button=el('opsSlowLoad');
 button.disabled=true;
 el('opsSlow').replaceChildren();
 text('opsSlowNote','');
 try {
   const rows=await api(opsPath+'/tails');
   opsTable('opsSlow',['运行 ID','排队','执行','最慢计费阶段','该次计费','其中锁等待','数据库内','显式事务收尾','获取连接峰值'],
     rows.map(slowBillingRow));
   text('opsSlowNote','共 '+rows.length+' 笔 · '+new Date().toLocaleTimeString());
 } finally {
   button.disabled=false;
 }
});
async function opsRefresh(){
 const serial=++opsRequest;
 const d=await api(opsPath+'/overview?minutes='+value('opsWindow'));
 if(serial!==opsRequest)return;
 const {traffic:t,runs:r,usage:u,load:l}=d;
 text('opsUpdated','规则 v'+d.revision+' · 更新于 '+new Date().toLocaleTimeString());
 const metrics=[['入口请求',t.requests,'直接检索 '+t.searches+' · 拒绝 '+t.rejected],
  ['运行 P99',r.p99==null?'—':r.p99+' ms','P50 / P95　'+(r.p50??'—')+' / '+(r.p95??'—')+' ms'],
  ['滚动 TPM',u.tpm,'QPS '+t.qps+' · RPM '+t.rpm],['今日估算费用',money(u.daily_nano),'UTC 日 · 含在途预留'],
  ['模型调用',u.calls,'降档 '+u.downgraded+' · 阻止 '+u.blocked+' · 估算 '+u.estimates],
  ['当前在途 / 上限',(l.queued+l.running+l.searches)+' / '+l.limit,'排队 '+l.queued+' · 执行 '+l.running+' · 检索 '+l.searches],['排队 P95',(r.queue_p95??'—')+' ms','接纳到 Worker 领取'],
  ['入口锁 P95',(r.lock_p95_us??'—')+' μs','数据库往返及等待']];
 el('opsMetrics').replaceChildren(...metrics.map(([label,v,tip])=>{
    const card=make('div','','panel');card.append(make('small',label),make('h2',String(v)),make('small',tip));return card;
 }));
 text('opsAlerts',d.alerts.join('　/　')||'所选窗口未触发告警');
 el('opsAlerts').classList.toggle('attention',!!d.alerts.length);
 text('opsReasons','运行 '+r.runs+' 次 · 失败 '+r.failures+' 次　'+(d.reasons.map(x=>x.outcome+' × '+x.occurrences).join('　')||'暂无尝试'));
 opsTable('opsCircuits',['策略','供应商','模型','失败数','冷却截止','探测中'],d.circuits.map(x=>[x.policy,x.provider,x.model,x.failures,x.openUntil,x.probing?'是':'否']));
 opsTable('opsRecent',['时间','调用','模型','版本','处理','依据','输入 / 输出','估算费用','耗时 ms','运行 ID'],d.recent.map(x=>[
   new Date(x.created_at).toLocaleTimeString(),x.origin,x.model,x.revision,x.decision+' · '+x.outcome,basisText[x.basis],
   x.input_tokens+' / '+x.output_tokens,money(x.cost_nano),x.elapsed_ms,x.run_id]));
}
async function opsStatement(){
 const day=value('opsDay');
 const s=await api(opsPath+'/statement?day='+day);
 if(day!==value('opsDay'))return;
 statementData=s;
 text('opsReconcile',s.day+' · 明细 '+money(s.ledgerNano)+' · 计数器 '+money(s.counterNano)+' · 差额 '+money(s.differenceNano));
 opsTable('opsBill',['模型','版本','来源','计量','调用','输入 / 输出','单价（入 / 出）','金额'],s.entries.map(x=>[
  x.model,x.revision,x.origin,basisText[x.basis],x.calls,x.input_tokens+' / '+x.output_tokens,
  x.input_rate/1000+' / '+x.output_rate/1000,money(x.cost_nano)]));
}
async function loadGovernance(){
 const [head,versions,providers]=await Promise.all([api(opsPath),api(opsPath+'/versions'),api('/admin/models/providers')]);
 opsHead=head.revision;
 text('opsAudit','按需核对，不修改策略。');
 text('opsTitle','项目规则 · v'+opsHead);
 el('opsFieldset').disabled=me.role!=='OWNER';
 text('opsRole',me.role==='OWNER'?'保存后覆盖项目当前规则。已预留的调用沿用原费率。':'仅项目所有者可以发布新版本。');
 el('opsModels').replaceChildren(...[...providers.flatMap(p=>p.allowedModels.map(m=>p.alias+'/'+m)),'rerank/qwen3.7-text-rerank'].map(v=>new Option(v,v)));
 displayRules(head.config);
 el('opsVersions').replaceChildren(...versions.slice(0,12).map(v=>action('载入 v'+v.revision,()=>displayRules(v.config))));
 el('opsDay').value=new Date().toISOString().slice(0,10);
 await Promise.all([opsRefresh(),opsStatement()]);
}
listen(el('opsVerify'),'click',async()=>{
 const d=await api(opsPath+'/windows');
 const a=d.audit;
 const status=a.requestDifferences||a.tokenDifferences?'存在差异，先切回明细':'分桶一致';
 text('opsAudit','已发布 v'+d.revision+' · '+d.effective+' · '+status+' · 请求差异 '+a.requestDifferences+
    ' 桶，Token 差异 '+a.tokenDifferences+' 桶 · '+new Date(a.measuredAt).toLocaleTimeString());
});
listen(el('opsAdd'),'click',()=>rateRow());
listen(el('opsRefresh'),'click',opsRefresh);
listen(el('opsWindow'),'change',opsRefresh);
listen(el('opsDay'),'change',opsStatement);
listen(el('opsQuery'),'click',opsStatement);
listen(el('opsExport'),'click',async()=>{
 await opsStatement();
 if(!statementData||statementData.day!==value('opsDay'))return;
 const a=make('a');
 a.download='cloudweave-'+statementData.day+'.json';
 a.href=URL.createObjectURL(new Blob([JSON.stringify(statementData,null,2)],{type:'application/json'}));
 a.click();setTimeout(()=>URL.revokeObjectURL(a.href),1000);
});
listen(el('opsForm'),'submit',async()=>{
 const prices={};
 for(const row of el('opsPrices').children){
   const [name,i,o]=[...row.querySelectorAll('input')].map(x=>x.value.trim());
   if(!name.includes('/')||Object.hasOwn(prices,name))throw Error('请检查模型名称或重复的费率');
   prices[name]={input:Math.round(Number(i)*1000),output:Math.round(Number(o)*1000)};
 }
 const config={prices,allowDowngrade:el('opsCheaper').checked};
 if(value('opsMode'))config.windowMode=value('opsMode');
 for(const [k] of opsFields)config[k]=Number(value('ops-'+k));
 if(!confirm('确认对整个项目发布资源规则？'))return;
 const saved=await api(opsPath,'PUT',{expectedRevision:opsHead,enabled:true,config});
 await loadGovernance();notify('已发布项目规则 v'+saved.revision);
});
listen(el('runTrace'),'click',async()=>{
 const run=reportedRun;
 if(!run)return;
 const t=await api('/v1/runs/'+run.runId+'/trace');
 if(reportedRun!==run)return;
 const items=['排队 '+(t.queue_ms??'—')+' ms　总耗时 '+(t.total_ms??'—')+' ms　'+(t.failure||t.status),
   ...t.steps.map(x=>[x.seq,x.stage||x.kind,x.returned_tool||'',x.pressure||'',x.stage_ms==null?'':x.stage_ms+' ms',x.created_at||''].join('　')),
   ...t.usage.map(x=>[x.origin,x.decision,basisText[x.basis],x.input_tokens+' 入 / '+x.output_tokens+' 出',(x.elapsed_ms??'—')+' ms'].join('　')),
   ...t.attempts.map(x=>x.outcome+'　'+x.duration_ms+' ms')];
 el('runTimeline').replaceChildren(...items.map(x=>make('div',x)));
});
