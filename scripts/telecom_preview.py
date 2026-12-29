"""Use the local operator session only on the pinned loopback origin."""
import json, os, urllib.request, urllib.error
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None
http=urllib.request.build_opener(NoRedirect(),urllib.request.ProxyHandler({}))
def api(path,body=None,method=None,review=False,headers=None):
    if not path.startswith('/') or path.startswith('//'):
        raise ValueError('Local paths only')
    token=os.environ['CW_REVIEW_TOKEN' if review else 'CW_ADMIN_TOKEN']
    req=urllib.request.Request('http://127.0.0.1:8186'+path,
        data=None if body is None else json.dumps(body).encode(),method=method,
        headers={'Authorization':'Bearer '+token,'Content-Type':'application/json',**(headers or {})})
    try:
        with http.open(req,timeout=115) as resp:
            return json.loads(resp.read() or b'null')
    except urllib.error.HTTPError as e:
        err=json.loads(e.read() or b'{}')
        raise RuntimeError(path,e.code,err.get('code'),str(err.get('message',''))[:130]) from None

KB='telco-line-guide'
AGENT='telco-line-desk'
TOOL='telco_lookup_ticket'
SAMPLE='请查询专线工单进度，说明故障通报时限和下一步建议。'
DOCUMENTS={
    'outage': ('专线抢修手册 · 全阻与进度通报',
        '【演练制度】专线工单进度查询时，先核对工单的影响范围与状态。'
        '专线全阻、跨域光路中断且无备路，按 P1 故障处理。网络支撑组牵头，首次通报时限为受理后 15 分钟，'
        '其后每 30 分钟更新进展，直到业务恢复。下一步应核对光功率与传输告警，协调两端排查。'
        '通报时间并非预计修复时间。未收到恢复回执，不能宣称已修复。'),
    'degraded': ('专线抢修手册 · 丢包与主备切换',
        '【演练制度】专线工单进度查询中，若主链路丢包而备路已承载业务，按 P2 故障跟进。'
        '故障首次通报时限为受理后 30 分钟，其后每 60 分钟更新进展。'
        '下一步由接入维护组核查端口误码并观察备路质量，未经变更授权不得切回主路。切换成功不代表故障消除。'),
    'restored': ('专线抢修手册 · 恢复观察与回访',
        '【演练制度】专线故障恢复观察期仍需通报工单进度。链路恢复后持续观察 30 分钟，核对双向连通性、时延和丢包。'
        '下一步由客户经理回访问询。观察完成且客户确认后方可申请结单。只读查询不能代替回访或直接关单。')
}

def resources():
    if api('/v1/me')['project']!='line-a':
        raise ValueError('Wrong project')
    providers={x['alias']:x for x in api('/admin/models/providers')}
    existing={x['key']:x for x in api('/admin/models')}
    for key,alias,name,model in [('line-chat','chat','专线演练 · DeepSeek','deepseek-v4-flash'),
                                 ('line-embed','embed','专线演练 · 通义向量','qwen3.7-text-embedding')]:
        p=providers[alias]
        if not p['configured'] or model not in p['allowedModels']:
            raise ValueError('Preview model unavailable')
        chat=alias=='chat'
        cfg=dict(name=name,kind=p['kind'],provider=alias,model=model,tools=chat,streaming=chat,
                 maxTokens=2048 if chat else None,temperature=None)
        if key in existing:
            row=existing[key]
            if (row['revision']!=1 or not row['enabled']
                    or any(row['config'].get(k)!=v for k,v in cfg.items())):
                raise ValueError('Model alias already in use: '+key)
        else:
            api('/admin/models/'+key,dict(expectedRevision=0,config=cfg,enabled=True),'PUT')
        print(key,model)
    docs={x['key']:x for x in api('/admin/knowledge-bases/documents') if x['kb']==KB}
    if any(k not in DOCUMENTS or v['revision']!=1 or v['title']!=DOCUMENTS[k][0] for k,v in docs.items()):
        raise ValueError('Conflicting library')
    for key,(title,text) in DOCUMENTS.items():
        if key not in docs:
            api(f'/admin/knowledge-bases/{KB}/documents/{key}',
                dict(title=title,text=text,embeddingRef='line-embed@1'),'PUT')
        print('document',key)
    r=api(f'/v1/knowledge-bases/{KB}/search',dict(query=SAMPLE,topK=3))
    if not r['items']:
        raise ValueError('No material retrieved')
    print('retrieved',[x['documentKey'] for x in r['items']])


def enroll():
    principal=api('/v1/me')
    peer=api('/v1/me',review=True)
    if (principal['project']!='line-a' or principal['role']!='OWNER' or peer['project']!=principal['project']
            or peer['user']!='line-reviewer' or peer['user']==principal['user']):
        raise ValueError('Two distinct local preview identities required')
    path='/admin/mcp/registrations'
    proposal=dict(server='telco',remote='lookup_ticket',purpose='只读查询合成专线工单的状态、影响范围和处置进展',
                  exclusion='写操作、派单、退费或修改工单',example='WO-2026-001',maxChars=1200,reconnect=True)
    row=next((r for r in api(path) if r['alias']==TOOL),None)
    if row is None:
        row=api(path,proposal,review=True)
    if row['config']!=proposal or row['submittedBy']!=peer['user'] or row['parameter']!='workOrderId':
        raise ValueError('Conflicting registration')
    if row['status']=='PENDING':
        api(path+'/'+TOOL+'/decision',dict(status='APPROVED',reason='回环演练服务，仅开放合成专线工单只读查询'))
    if TOOL not in api('/admin/tools'):
        raise ValueError('Tool not available')
    print('registered',TOOL)


def publish():
    if api('/v1/me')['project']!='line-a' or TOOL not in api('/admin/tools'):
        raise ValueError('Missing preview resources')
    if any(x['agentKey']==AGENT for x in api('/admin/agents')):
        raise ValueError('Agent already exists. Inspect in the console before editing.')
    spec=dict(name='专线工单助手',description='合成演练 · 只读查单，需另一人审批。工单号可填 WO-2026-001（全阻）、WO-2026-002（丢包）或 WO-2026-003（恢复）。试问「'+SAMPLE+'」',
              mode='COMPOSED',knowledgeBase=KB,topK=3,historyTurns=0,timeoutSeconds=90,
              modelRef='line-chat@1',tools=[TOOL],requiredTools=[TOOL],inputNames=['workOrderId'],
              limits=dict(historyChars=12000,toolCalls=1),
              instructions='你是运营商专线保障值班助手。每轮必须先且仅调用一次 telco_lookup_ticket，参数 workOrderId 原样使用本次表单的工单号。'
              '回复用简洁中文，分为「工单进度」「判断依据」「下一步建议」。进度写明合成演练、工单号、回执编号和实际状态，仅依据本次工具返回。'
              '判断依据只说明哪个业务事实适用哪条手册规则，引用匹配的资料编号，保留方括号。只讲当前故障类型的制度。'
              '不得把通报时限当作修复承诺，不擅自派单或关单。未找到工单就说明查无此单，不推断故障。')
    policy=dict(expectedRevision=0,ttlSeconds=900,rules=[dict(tool=TOOL,mode='SINGLE')])
    path='/admin/agents/'+AGENT
    saved=api(path+'/configured-draft',dict(expectedRevision=0,spec=spec,policy=policy),'PUT')
    if saved['policy']['rules']!=policy['rules'] or saved['draft']['revision']!=1:
        raise ValueError('Check approval policy before release')
    api(path+'/publish',dict(revision=1,expectedDeploymentVersion=0))
    print('published',AGENT)


def enable_thinking():
    """Opt in only the original synthetic release, preserving all approval settings."""
    path='/admin/agents/'+AGENT
    current=api(path)
    spec=current['spec']
    policy=api(path+'/tool-policy')
    if (api('/v1/me')['project']!='line-a' or current['revision']!=1 or current['deploymentVersion']!=1
            or spec.get('knowledgeBase')!=KB or spec.get('modelRef')!='line-chat@1'
            or spec['tools']!=[TOOL] or spec['requiredTools']!=[TOOL]
            or policy['rules']!=[dict(tool=TOOL,mode='SINGLE')]):
        raise ValueError('Only an unchanged preview release can opt in here. Use the console instead.')
    if any(row['agentKey']==AGENT for row in api('/admin/tool-approvals',review=True)):
        raise ValueError('Resolve pending preview requests before publishing a new version')
    versions={x['revision']:x for x in api('/admin/models') if x['key']=='line-chat'}
    config=versions[1]['config'].copy()
    if config.get('model')!='deepseek-v4-flash' or config.get('provider')!='chat' or not config['tools']:
        raise ValueError('Unexpected preview provider')
    config.update(name='专线演练 · DeepSeek 思考流',streaming=True,thinking=True,maxTokens=4096)
    if set(versions)=={1}:
        api('/admin/models/line-chat',dict(expectedRevision=1,config=config,enabled=True),'PUT')
        versions={x['revision']:x for x in api('/admin/models') if x['key']=='line-chat'}
    if set(versions)!={1,2} or versions[2]['config']!=config or not versions[2]['enabled']:
        raise ValueError('Inspect line-chat@2 before release')
    spec['modelRef']='line-chat@2'
    api(path,dict(expectedRevision=1,spec=spec),'PUT')
    api(path+'/publish',dict(revision=2,expectedDeploymentVersion=1))
    if api(path+'/tool-policy')!=policy:
        raise ValueError('Confirm the approval settings')
    print('published',AGENT,'line-chat@2 · thinking · SINGLE')


if __name__=='__main__':
    import argparse
    actions=dict(resources=resources,enroll=enroll,publish=publish,thinking=enable_thinking)
    parser=argparse.ArgumentParser(description="Configure the isolated telecom preview. Resources calls the embedding API.")
    parser.add_argument("step",choices=list(actions))
    actions[parser.parse_args().step]()
