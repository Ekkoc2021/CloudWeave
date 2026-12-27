"""Run only against the throwaway isolated worker. Never log the authorization value."""
import json
import os
import urllib.request
import urllib.error

def call(project, name, expected, token=None, **extra):
    body=json.dumps(dict(name=name,text="one\ntwo\none",**extra)).encode()
    req=urllib.request.Request("http://127.0.0.1:18196/execute",body,
        headers={"X-Project":project,"Authorization":"Bearer "+(token or os.environ["CW14_TOKEN"])})
    try:
        result=urllib.request.urlopen(req, timeout=8)
    except urllib.error.HTTPError as e:
        result=e
    with result:
        assert result.status==expected,result.status
        return result.read().decode()

assert call("line-a","isolate_unique",200)=="one\ntwo"
assert json.loads(call("line-a","isolate_counts",200))==dict(lines=3,distinct=2,duplicates=1)
call("line-b","isolate_counts",403)
call("line-a","isolate_counts",403,"invalid")
call("line-a","unknown",400)
call("line-a","isolate_unique",400,path="unused")
print("PASS dedicated box: order, counts, wrong project, missing grant, unsupported operation and extra parameter")
