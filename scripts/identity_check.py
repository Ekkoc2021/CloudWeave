"""Scope, activation, revocation and factor acceptance. Only use on an empty isolated fixture."""
from concurrent.futures import ThreadPoolExecutor
import base64
import hashlib
import hmac
import json
import os
import secrets
import struct
import time

from workspace_identity_check import BASE, DENY, request, login, enter


def otp(secret, tick):
    digest = hmac.digest(base64.b32decode(secret), struct.pack(">Q", tick), hashlib.sha1)
    offset = digest[-1] & 15
    value = int.from_bytes(digest[offset:offset+4], "big") & 0x7fffffff
    return "%06d" % (value % 1_000_000)


def post(op, data, session=None, expected=(200,)):
    return request("/identity/" + op, session, data, expected)


def race():
    status = request("/identity/status")
    assert not status["initialized"] and status["setupEnabled"] and status["mfaAvailable"]
    password = secrets.token_hex(18)
    common = dict(password=password, displayName="管理员", username="primary",
                  setupToken=os.environ["CW_SETUP_TOKEN"])
    post("setup", {**common, "setupToken": secrets.token_hex(32)}, expected=DENY)
    post("setup", {**common, "password": "too-short"}, expected=(400,))
    def candidate(i):
        name = "candidate-" + str(i)
        result = post("setup", {**common, "username": name}, expected=(200,409))
        return name if result.get("ok") else None
    with ThreadPoolExecutor(max_workers=4) as pool:
        winners = list(filter(bool, pool.map(candidate, range(4))))
    assert len(winners)==1
    status = request("/identity/status")
    assert status["initialized"] and not status["setupEnabled"]
    post("setup", common, expected=(409,))
    print("PASS setup credential, weak password, four simultaneous requests one winner; replay closed")
    return winners[0], password, status


def factor(name, password, required):
    current = post("login", dict(username=name, password=password))
    assert current["mustEnroll"] == required
    session = current["token"]
    if required:
        request("/identity/overview", session, expected=DENY)
        post("admin/tenant", dict(key="fail", name="不允许",enabled=True,version=0),session,DENY)
        post("enter",dict(project="line-a"),session,DENY)
    else:
        overview = request("/identity/overview",session)
        assert len(overview["accounts"]) == 1 and overview["me"]["superAdmin"]
    enrollment = post("mfa/start", {"password":password},session)
    seed = enrollment["secret"]
    tick = int(time.time() // 30)
    post("mfa/confirm",dict(otp=otp(seed,tick-1)),session)
    request("/identity/overview",session,expected=DENY)
    body = dict(username=name,password=password)
    post("login",body,expected=DENY)
    post("login",{**body,"otp":otp(seed,tick-1)},expected=DENY)
    current = post("login",{**body,"otp":otp(seed,tick)})
    assert not current["mustEnroll"]
    session = current["token"]
    post("login",{**body,"otp":otp(seed,tick)},expected=DENY)
    actions=request("/identity/overview",session)
    serialized=json.dumps(actions)
    assert all(v not in serialized for v in [session,password,seed])
    if required:
        post("mfa/disable",dict(password=password,otp=otp(seed,tick+1)),session,DENY)
        print("PASS forced enrollment, OTP replay rejected, cannot disable mandatory MFA")
    else:
        post("mfa/disable",dict(password=password,otp=otp(seed,tick+1)),session)
        request("/identity/overview",session,expected=DENY)
        print("PASS manual enrollment, MFA logging, replay rejected, factor change revoked sessions")
    return session


def lifecycle(name,password):
    root,second=login(name,password),login(name,password)
    old=os.environ["CW_ADMIN_TOKEN"]
    request("/identity/overview",old,expected=DENY)
    request("/v1/me",root,expected=DENY)
    request("/admin/agents",root,expected=DENY)
    project=enter(root,"line-a")
    assert request("/v1/me",project)["role"]=="OWNER"
    request("/identity/overview",project,expected=DENY)
    request("/v1/console/logout",project,{})
    request("/v1/me",project,expected=DENY)
    project=enter(root,"line-a")
    current=request("/identity/overview",root)
    other=next(s["id"] for s in current["sessions"] if not s["current"])
    post("revoke",dict(id=other),root)
    request("/identity/overview",second,expected=DENY)
    post("logout",{},root)
    request("/v1/me",project,expected=DENY)
    request("/identity/overview",root,expected=DENY)
    assert request("/v1/me",old)["role"]=="OWNER"
    print("PASS token isolation, project exit, cross-session revocation, logout cascade, bootstrap compatibility")
    session=login(name,password)
    temporary,new,reset=(secrets.token_hex(20) for _ in range(3))
    username="operator"
    data=dict(username=username, displayName="一线运维", superAdmin=False,enabled=True)
    post("admin/account",{**data,"version":0,"password":temporary},session)
    temp=login(username,temporary)
    request("/identity/overview",temp,expected=DENY)
    post("password",dict(currentPassword=temporary,password=new),temp)
    active=login(username,new)
    post("admin/reset",dict(username=username,version=2,password=reset,clearMfa=False),session)
    request("/identity/overview",active,expected=DENY)
    post("login",dict(username=username,password=new),expected=DENY)
    assert post("login",dict(username=username,password=reset))["mustChangePassword"]
    post("admin/account",{**data,"username":name,"version":1,"enabled":False},session,(400,))
    assert not any(v in json.dumps(request("/identity/overview",session)) for v in [temporary,new,reset])
    print("PASS reset, temporary password gate, self-disable blocked, sensitive data not in overview")
    for _ in range(10):
        post("login",dict(username="absent",password=secrets.token_hex(12)),expected=(401,))
    post("login",dict(username="absent",password=secrets.token_hex(12)),expected=(429,))
    print("PASS shared login budget 429")


if __name__ == "__main__":
    name,password,status=race()
    session=factor(name,password,status["mfaRequired"])
    if not status["mfaRequired"]:
        lifecycle(name,password)
    else:
        # Empty deployment without any static administrator.
        post("admin/tenant",dict(key="telecom",name="通信",enabled=True,version=0),session)
        post("admin/project",dict(key="trial",tenant="telecom",name="试点",enabled=True,version=0),session)
        assert request("/v1/me",enter(session,"trial"))["role"]=="OWNER"
        print("PASS zero bootstrap projects -> first tenant + first project -> OWNER")
