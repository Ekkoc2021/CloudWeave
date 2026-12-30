"""Compare the same read using bootstrap and console project grants. Isolated fixture only."""
import http.client
import json
import os
import secrets
import statistics
import sys
import time
from workspace_identity_check import BASE, request, enter

def compare():
    credential=os.environ["CW_ADMIN_TOKEN"]
    original="--before" in sys.argv
    headers={"static":credential}
    samples={"static":[]}
    logins=[]
    views=[]
    conn=http.client.HTTPConnection("127.0.0.1",18357,timeout=10)
    def call(path,token=None,data=None):
        start=time.perf_counter_ns()
        h={"Content-Type":"application/json"}
        if token:
            h["Authorization"]="Bearer "+token
        conn.request("GET" if data is None else "POST",path,None if data is None else json.dumps(data),h)
        r=conn.getresponse()
        result=json.loads(r.read())
        elapsed=(time.perf_counter_ns()-start)/1_000_000
        assert r.status==200, (path,r.status)
        return round(elapsed,3),result
    try:
        if not original:
            assert not request("/identity/status")["initialized"]
            user=dict(username="bench-admin",password=secrets.token_hex(20))
            request("/identity/setup",body=dict(**user,displayName="合成对照",setupToken=os.environ["CW_SETUP_TOKEN"]))
            for i in range(10):
                elapsed,result=call("/identity/login",data=user)
                session=result["token"]
                if i:logins.append(elapsed)
                if i<9:call("/identity/logout",session,{})
            headers["console"]=enter(session,"line-a")
            samples["console"]=[]
        for i in range(55):
            for name in (list(headers) if i%2 else list(reversed(headers))):
                elapsed,profile=call("/v1/me",headers[name])
                assert profile["project"]=="line-a" and profile["role"]=="OWNER"
                if i>=5:samples[name].append(elapsed)
            if not original:
                elapsed,_=call("/identity/overview",session)
                if i>=5:views.append(elapsed)
        if not original:
            call("/identity/logout",session,{})
            samples.update(login=logins,overview=views)
        print(json.dumps(dict(unit="ms",samples=samples,
                median={key:round(statistics.median(v),3) for key,v in samples.items()})))
    finally:
        conn.close()

if __name__=="__main__":
    compare()
