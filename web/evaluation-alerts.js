'use strict';
// The server scopes every read and returns a separate, redacted view to an independent OWNER.
(() => {
  const tab=el('evAlerts'), root='/admin/evaluations', alerts=root+'/alerts';
  const status={ACTIVE:'监控中',STOPPED:'已停用',BLOCKED:'已阻断',OPEN:'待构建回归',
    REGRESSION:'待复测',FAILED:'复测未通过',VERIFIED:'待独立复核',REWORK:'退回再测',
    CLOSED:'复核关闭',READ:'已读',AUTO_DRAFT:'系统已生成回归题集'};
  const reason={SAFETY:'单题安全失败',MISSING:'指标缺测',LOW:'低于下限',DROP:'较基线下降',
    CASE_THRESHOLD:'单题低于下限或降幅超限'};
  const metrics={task:'任务达成',execution:'执行成功',abstention:'拒答判断',expected:'预期命中',
    safety:'禁词安全',reference:'参考相似度',hit:'召回命中',mrr:'倒数排名',recall:'召回率',
    faithfulness:'证据支持',planning:'工具顺序',tools:'工具选择',skills:'技能',
    memoryRecency:'最新记忆采用',memoryConflict:'记忆冲突',mcpRecovery:'MCP 恢复',judge:'裁判'};
  const percent=x=>x==null?'未测':(x*100).toFixed(1)+'%';
  const time=x=>new Date(x).toLocaleString();
  const named=(tag,id)=>Object.assign(make(tag),{id});
  let epoch=0, selected=0, offset=0, jobs=[], jobCount=0;
  const visible=n=>n===epoch&&!tab.hidden&&!el('evaluations').hidden&&me?.admin&&token;
  function field(label,node){
    const wrap=make('label',label);
    wrap.append(node);return wrap;
  }
  function numeric(id,value,max){
    return Object.assign(named('input',id),{type:'number',min:'0',max:String(max),required:true,
      step:max===1?'any':'1',value:String(value)});
  }
  function populate(select,filter){
    const old=select.value;
    select.replaceChildren(new Option('选择已完成批次',''));
    for(const j of jobs.filter(filter)){
      select.add(new Option([j.name,j.agentKey||j.external?.alias||'本地回放',time(j.finishedAt),j.id].join(' · '),j.id));
    }
    if(old&&jobs.some(j=>j.id===old&&filter(j)))select.value=old;
    select.required=true;
  }
  const jobSelect=(id,filter=()=>true)=>{
    const node=named('select',id);populate(node,filter);return node;
  };

  async function reload(more=false){
    const n=++epoch;
    ++selected;
    tab.replaceChildren();jobs=[];jobCount=0;
    if(!more)offset=0;
    if(!visible(n))return;
    const [page,batches]=await Promise.all([api(alerts+'?offset='+offset),api(root+'/jobs')]);
    if(!visible(n))return;
    jobs=batches.filter(j=>j.status==='COMPLETED');jobCount=batches.length;
    const box=make('div','','panel stack');
    const bar=make('div','','row');
    bar.append(make('h2','质量告警 · '+page.unread+' 条未读'),action('刷新',()=>reload(true)));
    if(offset>0)bar.append(action('上页',()=>{offset-=50;return reload(true);}));
    if(page.alerts.length===50||page.rules.length===50)
      bar.append(action('下页',()=>{offset+=50;return reload(true);}));
    const note=make('p','静默期内仍记录每个异常批次。开启收件箱后，每个规则在静默期只提醒一次。无外部消息。','evCue');
    const list=named('div','evAlertList');list.className='stack';
    const detail=named('div','evAlertDetail');detail.className='stack';
    for(const c of page.alerts){
      const label=[c.unread?'未读':c.mine?'我的':'同项目复核',status[c.state],metrics[c.metric]||c.metric,
        c.reasons.map(x=>reason[x]||x).join('、'),percent(c.current),c.affected+' 题',time(c.createdAt)].join(' · ');
      const b=action(label,()=>open(n,c.id,detail));
      b.dataset.alertId=c.id;
      list.append(b);
    }
    if(!page.alerts.length)list.append(make('small','本页暂无告警。先选择基线，完成同版题集的下一批评测后再查看。'));
    box.append(bar,note,list,detail);
    const config=make('div','','panel stack');
    config.append(make('h2','监控规则'),make('p','选择本人已完成的基线。只比较同题集版本、同助手或同采集别名、同模式、同裁判版本且完成时间不早于基线的批次。'));
    const form=make('form','','stack');
    const baseline=jobSelect('evAlertBase');
    const metric=named('select','evAlertMetric');
    for(const [key,label] of Object.entries(metrics))metric.add(new Option(label+' · '+key,key));
    const minimum=numeric('evAlertMin',.9,1),drop=numeric('evAlertDrop',.05,1),quiet=numeric('evAlertQuiet',60,10080);
    const inbox=Object.assign(named('input','evAlertInbox'),{type:'checkbox',checked:true});
    const layout=make('div','','evLimits');
    layout.append(field('指标',metric),field('最低均分 0–1',minimum),field('最大降幅 0–1',drop),field('静默分钟',quiet));
    const button=make('button','保存并启用','primary');button.id='evAlertCreate';
    form.append(field('基线批次',baseline),layout,field('提醒到我的站内收件箱',inbox),button);
    listen(form,'submit',async()=>{
      if(!visible(n))return;
      await api(alerts+'/rules','POST',{baseline:baseline.value,metric:metric.value,minScore:+minimum.value,
        maxDrop:+drop.value,quietMinutes:+quiet.value,inbox:inbox.checked});
      if(visible(n))await reload();
    });
    const next=action('加载更早批次',async()=>{
      const more=await api(root+'/jobs?offset='+jobCount);
      if(!visible(n))return;
      jobCount+=more.length;
      jobs.push(...more.filter(j=>j.status==='COMPLETED'&&!jobs.some(x=>x.id===j.id)));
      populate(baseline,()=>true);
      populate(manual,()=>true);
      const check=el('evAlertVerifyJob');
      if(check)populate(check,j=>j.suiteId===check.dataset.suite);
      next.hidden=more.length<100;
    });
    next.hidden=batches.length<100;
    const manual=jobSelect('evAlertScanJob');
    config.append(form,next,make('h3','手动补查'),field('待检查批次',manual),
      make('small','适合历史复盘。对同一规则与批次重复检查，只返回已有记录。停用规则不删除历史。'));
    for(const r of page.rules){
      const s=r.spec,row=make('div','','evCue');
      const base=jobs.find(j=>j.id===s.baseline);
      row.append(make('p',[status[r.state],base?.name||s.baseline,metrics[s.metric]||s.metric,
        '下限 '+percent(s.minScore),'降幅 '+percent(s.maxDrop),s.inbox?'静默 '+s.quietMinutes+' 分钟':'仅记录'].join(' · ')));
      if(r.state==='ACTIVE'){
        const path=alerts+'/rules/'+r.id;
        const controls=make('div','','actions');
        controls.append(action('检查所选批次',async()=>{
          if(!manual.value)throw Error('请选择待检查批次');
          const result=await api(path+'/scan','POST',{job:manual.value});
          if(!visible(n))return;
          notify((result.duplicate?'已检查 · ':'')+(result.alert?'存在告警':'未触发告警'));
          await reload();
        }),action('停用',async()=>{
          if(!confirm('停用后不再自动扫描，原告警继续可查。'))return;
          await api(path+'/stop','POST',{});
          if(visible(n))await reload(true);
        }));
        row.append(controls);
      }
      config.append(row);
    }
    const wrap=make('div','','stack');
    wrap.append(box,config);tab.append(wrap);
  }

  async function open(n,id,detail){
    const seq=++selected;
    const path=alerts+'/'+id;
    const valid=()=>visible(n)&&seq===selected;
    const view=await api(path);
    if(!valid())return;
    const c=view.alert;
    detail.replaceChildren(make('h3',status[c.state]+' · '+(metrics[c.metric]||c.metric)));
    detail.append(make('p','基线 '+percent(c.baseline)+'，当前 '+percent(c.current)+'，下限 '+percent(c.minimum)+
      '，最大降幅 '+percent(c.maxDrop)+'。影响 '+c.affected+' 题。'));
    if(c.retest){
      const r=c.retest;
      const summary=make('div','','evCue');
      summary.append(make('strong','最近一次核验 · '+(r.passed?'通过':'未通过')),
        make('p','回归 '+r.total+' 题，含陪测 '+(r.total-c.affected)+' 题。原失败题实测 '+r.measured+'/'+c.affected+
          '，覆盖 '+percent(r.coverage)+'，最低分 '+percent(r.minimum)+'，均分 '+percent(r.mean)+'。'),
        make('small',time(r.at)+' · 通过要求整批报告达标且原失败题逐项恢复。'));
      detail.append(summary);
    }
    const log=make('ol');
    for(const h of view.history)log.append(make('li',time(h.at)+' · '+(status[h.action]||h.action)));
    detail.append(log);
    const row=make('div','','actions');
    async function change(action,payload={}){
      if(!valid())return;
      const updated=await api(path+'/'+action,'POST',{version:c.version,...payload});
      if(!valid())return;
      if(action==='regression')el('evRefresh').click();
      notify(status[updated.state]+' · 已记录');
      await reload(true);
      const target=el('evAlertDetail');
      if(target&&visible(epoch))await open(epoch,id,target);
    }
    if(c.mine){
      detail.append(make('small','来源批次 '+c.job),make('p','需回归题号 · '+c.failed.join('、')));
      if(c.unread)row.append(action('标为已读',()=>change('read')));
      if(c.state==='OPEN'){
        detail.append(make('small','默认只复制失败题。其他必测指标缺少标注或证据时保留原题集作为陪测，不降低门槛。'));
        row.append(action('生成失败题回归题集',()=>change('regression'),'primary'));
      }
      if(c.regression){
        detail.append(make('small','回归题集 '+c.regression));
        if(['REGRESSION','FAILED','REWORK'].includes(c.state)){
          detail.append(make('p','在运行页选择对应质量回归题集，完成新批次后刷新此页。请沿用原助手或回放来源。'));
          const pick=jobSelect('evAlertVerifyJob',j=>j.suiteId===c.regression);
          pick.dataset.suite=c.regression;
          detail.append(field('关联已完成的回归批次',pick));
          row.append(action('核验回归',()=>{
            if(!pick.value)throw Error('请选择回归批次');
            return change('verify',{job:pick.value});
          }));
        }
      }
      if(c.state==='VERIFIED')detail.append(make('p','复测已通过，等待同项目另一位负责人独立复核。'));
    }else{
      detail.append(make('small','只展示同项目的脱敏摘要。复核不会发布助手，也不会改变原批次的门禁。'));
      if(c.canReview){
        for(const [key,label] of [['ACCEPT','复核关闭'],['REWORK','退回再测']])
          row.append(action(label,()=>confirm('确认'+label+'？此操作将记入审计。')&&change('review',{decision:key})));
      }
    }
    detail.append(row);detail.scrollIntoView({block:'nearest'});
  }
  const observe=new MutationObserver(()=>reload().catch(e=>notify(e.message)));
  for(const elNode of [tab,el('evaluations')])observe.observe(elNode,{attributes:true,attributeFilter:['hidden']});
})();
