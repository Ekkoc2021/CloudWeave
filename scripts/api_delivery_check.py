"""Isolated API acceptance. Requires a loopback fixture with two notes and two answer chunks.
Creates synthetic members and releases only in the 18164 lab or the isolated 58900 gateway. Never use production keys.
"""
import json
import os
import urllib.request
import urllib.error
import uuid

BASE = ('http://127.0.0.1:58900' if os.getenv('CW_SOAK') == 'isolated'
        and os.getenv('CW_TEST_URL') == 'http://127.0.0.1:58900' else 'http://127.0.0.1:18164')
ADMIN=os.environ['CW_ADMIN_TOKEN']
TAG=uuid.uuid4().hex[:8]
AGENT='render-'+TAG
MEMBER='desk-'+TAG
PATH='/v1/agents/'+AGENT
BODY=dict(message='合成接口演练',inputs={})


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):
        return None


client=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())


def call(path,body=None,token=ADMIN,method=None,code=200,**headers):
    req=urllib.request.Request(BASE+path,method=method,data=json.dumps(body).encode() if body is not None else None,
            headers={'Authorization':'Bearer '+token,'Content-Type':'application/json',**headers})
    try:
        response=client.open(req,timeout=25)
    except urllib.error.HTTPError as err:
        response=err
    with response:
        if response.status!=code:
            print('unexpected',path,response.status)
            if response.status>=400:
                message=json.loads(response.read() or '{}')
                print(message.get('code'),message.get('message','')[:100])
            raise AssertionError('status')
        if 'text/event-stream' in response.headers.get('Content-Type',''):
            events=[json.loads(line[6:]) for line in response if line.startswith(b'data: ')]
            return events
        return json.loads(response.read() or 'null')


def member(name):
    path='/admin/access/members/'+name
    rights=dict(agents=[AGENT],objects=[],documents=[])
    profile=dict(enabled=True,role='VIEWER',channel='KEY',maxInFlight=2,delegable=False,rights=rights)
    call(path,dict(expectedVersion=0,profile=profile),method='PUT')
    return call(path+'/rotate',dict(expectedVersion=1,days=1))['token']


def publish(rev,mode,reasoning,steps,answer):
    dest='/admin/agents/'+AGENT
    policy=dict(mode=mode,reasoning=reasoning,steps=steps,answer=answer,
                reasoningMembers=[MEMBER] if reasoning!='OFF' else [])
    spec=dict(name='合成生产线演练',description='',instructions='synthetic',mode='CHAT',
              historyTurns=0,timeoutSeconds=30,topK=3,tools=[],inputNames=[],
              modelRef='stream-'+TAG+'@1',apiOutput=policy)
    result=call(dest,dict(expectedRevision=rev-1,spec=spec),method='PUT')
    assert result['spec']['apiOutput']==policy
    call(dest+'/publish',dict(revision=rev,expectedDeploymentVersion=rev-1))


def invoke(who,query='',idem=None,code=200):
    return call(PATH+'/invoke'+query,BODY,who,code=code,**{'Idempotency-Key':idem or uuid.uuid4().hex})


def texts(rows,kind):
    return ''.join(e.get('text','') for e in rows if e['type']==kind)


def verify():
    config=dict(name='合成接口模型',kind='CHAT',model='fixture64',provider='local64',
                maxTokens=512,tools=True,streaming=True,thinking=True)
    call('/admin/models/stream-'+TAG,dict(expectedRevision=0,config=config,enabled=True),method='PUT')
    publish(1,'AUTO','STREAM','STREAM','STREAM')
    allowed=member(MEMBER)
    excluded=member('other-'+TAG)
    assert call(PATH+'/contract',token=allowed)['apiOutput']['reasoning']=='STREAM'
    contract=call(PATH+'/contract',token=excluded)
    assert contract['apiOutput']['reasoning']=='OFF' and MEMBER not in json.dumps(contract)
    idem=uuid.uuid4().hex
    events=invoke(allowed,idem=idem)
    assert [r['seq'] for r in events]==list(range(1,len(events)+1))
    assert texts(events,'reasoning.delta')=='token-Atoken-B'
    assert texts(events,'answer.delta')=='查单完成'
    assert len([e for e in events if e['type']=='answer.delta'])>=2
    assert any(e['type']=='step.started' for e in events)
    run=events[-1]['result']['run']
    assert run['answer']=='查单完成'
    root='/v1/runs/'+run['runId']
    summary=invoke(allowed,'?stream=false',idem)
    assert summary['run']['runId']==run['runId']
    assert texts(summary['reasoning'],'reasoning.delta')=='token-Atoken-B'
    assert summary['steps'] and not summary['reasoningIncomplete']
    assert call(root+'/result',token=allowed)==summary
    rest=call(root+'/events',token=allowed,**{'Last-Event-ID':'2'})
    assert [r['seq'] for r in rest]==[r['seq'] for r in events[2:]]
    call(root+'/result',token=excluded,code=404)
    no=invoke(excluded,'?stream=false')
    assert 'reasoning' not in no and 'token-A' not in json.dumps(no)
    print('PASS SSE, JSON, cursor, named member, caller isolation, idempotency')

    publish(2,'JSON','FINAL','OFF','FINAL')
    invalid=uuid.uuid4().hex
    invoke(allowed,'?stream=true',invalid,406)
    data=invoke(allowed,idem=invalid)
    assert 'steps' not in data and texts(data['reasoning'],'reasoning.delta')=='token-Atoken-B'
    assert data['run']['answer']=='查单完成'
    private='/v1/runs/'+data['run']['runId']
    replay=call(private+'/events',token=allowed)
    assert all(e['type'] in ['run.started','cursor','run.completed'] for e in replay)
    assert 'steps' not in replay[-1]['result']
    assert 'token-A' not in json.dumps(replay[:-1])
    call(private+'/trace',token=allowed,code=403)
    call(private+'/outputs',token=allowed,code=403)
    assert call(root+'/result',token=allowed)==summary
    print('PASS JSON-only, hidden diagnostics, old release pinning')
    publish(3,'SSE','FINAL','STREAM','FINAL')
    invoke(allowed,'?stream=false',code=406)
    rows=invoke(allowed)
    assert any(e['type']=='step.started' for e in rows)
    assert not texts(rows,'reasoning.delta') and not texts(rows,'answer.delta')
    assert texts(rows[-1]['result']['reasoning'],'reasoning.delta')=='token-Atoken-B'
    assert rows[-1]['result']['run']['answer']=='查单完成'
    print('PASS SSE-only with mixed delivery')
    publish(4,'AUTO','OFF','FINAL','STREAM')
    rows=invoke(allowed)
    assert not texts(rows,'reasoning.delta') and texts(rows,'answer.delta')=='查单完成'
    assert not any(e['type']=='step.started' for e in rows)
    assert rows[-1]['result']['steps'] and 'reasoning' not in rows[-1]['result']
    print('PASS disabled reasoning and buffered steps')


if __name__=='__main__':
    verify()
