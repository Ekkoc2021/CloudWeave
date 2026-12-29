"""CloudWeave 合成回归，仅独立本地测试库和项目自带 lab 夹具。会新建测试记录。"""
import os,uuid,json,time
from concurrent.futures import ThreadPoolExecutor
from smoke import request,BASE,ADMIN,OTHER,VIEWER,TAG
import workflow_check as wf
from capability_check import proposal,REG,DISCOVER
from resilience_check import model
if not __debug__ or BASE!="http://127.0.0.1:18357" or os.getenv("CW_SOAK")!="isolated":
    raise SystemExit("Requires isolated loopback fixtures on 18357")
peer=os.environ["CW_REVIEW_TOKEN"]
logs=[]
def record(name,**observations):
    logs.append(dict(name=name,**observations))
    print(name,json.dumps(observations,ensure_ascii=False))
def probe(*args,**kw):
    try:
        return 200,request(*args,**kw)
    except AssertionError as e:
        _,status,body=e.args[0]
        try: code=json.loads(body).get('code')
        except ValueError: code=None
        return status,code
def race(n,func):
    with ThreadPoolExecutor(n) as pool:
        return list(pool.map(func,range(n)))
def verify():
    who=[request('/v1/me',token=t) for t in (ADMIN,OTHER,peer)]
    assert [(r['project'],r['role']) for r in who]==[('line-a','OWNER'),('line-b','OWNER'),('line-a','OWNER')]
    assert who[0]['user']!=who[2]['user']
    assert request(DISCOVER+'?limit=1')['total']==23
    record('fixture',identities=3,projects=2,mcpTools=23)
def test_mcp():
    used={r['alias'] for r in request(REG)}
    name=next(x['remote'] for x in request(DISCOVER+'?limit=50')['items'] if 'desk_'+x['remote'] not in used)
    alias='desk_'+name
    body=proposal(name)
    def listed():return alias in request('/admin/tools')
    def decide(reviewer,action='APPROVED'):
        return probe(REG+'/'+alias+'/decision',dict(status=action,reason='local synthetic audit '+TAG),token=reviewer)[0]
    first=request(REG,body)['status']
    pending=listed()
    same=decide(ADMIN)
    outsider=decide(OTHER)
    attempts=sorted(race(2,lambda _:decide(peer)))
    active=listed()
    from capability_check import turn,fixture
    from resilience_check import app
    fixture('normal')
    key=app('toolreview',model('no-tool',tools=True),None,mode='AGENT',tools=[alias],requiredTools=[alias],inputNames=['workOrderId'])
    turn(ADMIN,key)
    calls=fixture()['calls']
    revoke=decide(peer,'REVOKED')
    final=listed()
    blocked=probe('/v1/agents/'+key+'/runs',dict(message="MCP09",inputs=dict(workOrderId='WO-21')),status=202,**{'Idempotency-Key':uuid.uuid4().hex})[0]
    record("toolExecution",callsBeforeRevoke=calls,afterRevokeStatus=blocked,callsAfterRevoke=fixture()['calls'])
    assert calls==1 and blocked==403 and fixture()['calls']==1
    reapply=probe(REG,body)[0]
    record('mcp',initial=first,listedPending=pending,selfApprove=same,otherProject=outsider,
           simultaneous=attempts,approved=active,revoke=revoke,listedRevoked=final,resubmit=reapply)
    assert (first,pending,same,outsider,attempts,active,revoke,final)==('PENDING',False,403,404,[200,409],True,200,False)
def test_agent():
    ref=model('ok')
    key='review-'+TAG
    path='/admin/agents/'+key
    api='/v1/agents/'+key
    spec=dict(name='模拟专线助手',description='isolated audit',mode='CHAT',instructions='Answer concisely',
              modelRef=ref,historyTurns=0,topK=3,timeoutSeconds=15)
    change=dict(expectedRevision=0,spec=spec)
    check=dict(spec=spec,sample=dict(message='synthetic',inputs={}))
    pre=probe(path+'/preflight',check)[0]
    request(path,change,'PUT')
    stale=probe(path,change,'PUT')[0]
    outside=probe(path,token=OTHER)[0]
    low=probe(path+'/publish',dict(revision=1),token=VIEWER)[0]
    def publish(v):return request(path+'/publish',dict(revision=v))['id']
    v1=publish(1)
    retry=publish(1)
    record('draft',preflight=pre,staleSave=stale,crossProject=outside,userPublish=low,sameRelease=v1==retry)
    assert (pre,stale,outside,low,v1==retry)==(200,409,404,403,True)
    def run(idem,message='synthetic'):
        return request(api+'/runs',dict(message=message),status=202,**{'Idempotency-Key':idem})['runId']
    def finish(rid):
        request('/v1/runs/'+rid+'/events')
        return request('/v1/runs/'+rid)
    idem=uuid.uuid4().hex
    ids=set(race(8,lambda _:run(idem)))
    rid=next(iter(ids))
    status=finish(rid)['status']
    collision=probe(api+'/runs',dict(message='different'),**{'Idempotency-Key':idem})[0]
    outside=probe('/v1/runs/'+rid,token=OTHER)[0]
    calls=len(request('/admin/policies/attempts?runId='+rid))
    record('admission',concurrency=8,uniqueRunIds=len(ids),attempts=calls,terminal=status,changedInput=collision,otherProject=outside)
    assert (len(ids),status,collision,outside)==(1,'completed',409,404)
    flow=wf.publish('review',[wf.call('first',key,next='check'),wf.node('check','APPROVAL',review='OWNER',text='请复核',effect=dict(kind='EXPORT_REPORT'))])
    fid=wf.start(flow)['id']
    row=wf.wait(fid,'APPROVAL')['execution']
    def approve(token):
        return probe(wf.ROOT+fid+'/decisions',dict(action="APPROVE",epoch=row['epoch'],note='checked'),token=token)[0]
    report=wf.ROOT+fid+'/reports/check'
    before=probe(report)[0]
    missing=probe(wf.ROOT+fid+'/decisions',dict(action='APPROVE',epoch=row['epoch'],note=''),token=peer)[0]
    own=approve(ADMIN)
    other=approve(OTHER)
    approvals=sorted(race(4,lambda _:approve(peer)))
    state=wf.wait(fid)['execution']['status']
    replay=approve(peer)
    record('export',before=before,missingReason=missing,requester=probe(report)[0],reviewer=probe(report,token=peer)[0])
    assert (before,missing,probe(report)[0],probe(report,token=peer)[0])==(404,400,200,404)
    record('workflow',selfApprove=own,otherProject=other,peerRace=approvals,terminal=state,staleReplay=replay)
    assert (own,other,approvals,state,replay)==(403,404,[200,409,409,409],'COMPLETED',409)
    spec.update(instructions='Second version')
    request(path,dict(expectedRevision=1,spec=spec),'PUT')
    from access_check import MEMBERS,profile,scope,rotate,save
    member=MEMBERS+'/author-'+TAG
    save(member,profile(scope([key]),'DEVELOPER'))
    author=rotate(member)
    edit=probe(path,dict(expectedRevision=2,spec=spec),'PUT',token=author)[0]
    preview=probe(path+'/preflight',check,token=author)[0]
    record('developer',get=probe(path,token=author)[0],edit=edit,preflight=preview,publish=probe(path+'/publish',dict(revision=3),token=author)[0])
    assert edit==200 and preview==200 and logs[-1]['publish']==403
    assert request(path+'/preflight',check,token=author)['scope']=='STRUCTURE_ONLY'
    modelPath='/admin/models/'+ref.split('@')[0]
    config=dict(name='ok',provider='lab',model='ok',kind='CHAT',tools=False,streaming=False,maxTokens=256)
    request(modelPath,dict(expectedRevision=1,enabled=False,config=config),'PUT')
    pre=probe(path+'/preflight',check)[0]
    listed=any(a['agentKey']==key for a in request('/v1/agents?limit=100')['items'])
    contract=probe(api+'/contract')[0]
    code,result=probe(api+'/runs',dict(message='unavailable'),status=202,**{'Idempotency-Key':uuid.uuid4().hex})
    runData=finish(result['runId']) if code==200 else {}
    record('disabledModel',preflight=pre,listed=listed,contract=contract,admit=202 if code==200 else code,
           terminal=runData.get('status'),error=(runData.get('error') or {}).get('code'))
    assert pre==409 and not listed and contract==409 and code==409
    assert run(idem)==rid and request('/v1/runs/'+rid)['status']=='completed'
    record('history',idempotentReplay=True,previousRunReadable=True)
if __name__=='__main__':
    verify()
    test_mcp()
    test_agent()
