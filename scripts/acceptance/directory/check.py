"""Full production JNDI path against a synthetic LDAPS peer. Requires a new local test DB."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, HTTPRedirectHandler, ProxyHandler, build_opener

from ldaps_lab import BASE, READER, HOST, Directory, listen
from tls_lab import credentials


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def exercise(port, directory, setup, events):
    http = build_opener(ProxyHandler({}), NoRedirect())

    def call(path, body=None, auth=None, expected=200):
        headers = {"Content-Type": "application/json"}
        if auth:
            headers["Authorization"] = "Bearer " + auth
        payload = None if body is None else json.dumps(body).encode()
        url = f"http://{HOST}:{port}/identity/{path}"
        try:
            response = http.open(Request(url, payload, headers), timeout=12)
        except HTTPError as err:
            response = err
        with response:
            if response.status != expected:
                raise AssertionError((path, response.status, expected))
            return json.load(response) if expected == 200 else None

    def passed(note):
        assert not directory.errors
        events.append(note)
        print("PASS", note, flush=True)

    status = call("status")
    assert status["setupEnabled"] and not status["initialized"]
    root = dict(username="local-root", password=secrets.token_hex(22))
    call("setup", dict(root, displayName="演练管理员", setupToken=setup))
    admin = call("login", root)["token"]
    assert call("status")["ldapEnabled"]
    sync = "admin/sync"
    login = dict(username="directory-user", password=directory.password)
    for mode in ("untrusted", "wrong-san"):
        directory.mode = mode
        call(sync, {}, admin, 503)
        assert directory.events["bind-reader"] == 0
        passed(mode + " refused before reader bind (503)")
    directory.mode = "valid"
    first = call("ldap", login)
    assert first["unboundSubject"] and "token" not in first
    passed("valid but unmapped subject gets no session")
    directory.snapshot = "duplicate"
    call(sync, {}, admin, 400)
    assert len(call("overview", auth=admin)["accounts"]) == 1
    passed("duplicate immutable ID rejected without a partial import")
    directory.snapshot = "collision"
    assert call(sync, {}, admin) == dict(created=1, skipped=1, updated=0)
    directory.snapshot = "normal"
    assert call(sync, {}, admin) == dict(created=0, skipped=0, updated=0)
    accounts = {a["username"]: a for a in call("overview", auth=admin)["accounts"]}
    account = accounts["directory-user"]
    assert account["ldapSubject"] == first["unboundSubject"]
    assert account["department"] and not account["superAdmin"] and accounts["local-root"]["superAdmin"]
    passed("initial sync, local name collision skipped and unchanged snapshot idempotent")
    call("ldap", dict(login, password=secrets.token_hex(18)), expected=401)
    call("ldap", dict(login, username="absent"), expected=401)
    call("login", login, expected=401)
    assert directory.events["bind-invalid"] == 1
    passed("wrong bind credential, missing account and local password fallback rejected")
    directory.snapshot = "reassigned"
    call("ldap", login, expected=401)
    passed("entryUUID mismatch on user-bound reread rejected")
    directory.snapshot = "updated"
    assert call(sync, {}, admin) == dict(created=0, skipped=0, updated=1)
    current = call("ldap", login)["token"]
    user = call("overview", auth=current)["me"]
    assert user["username"] == "directory-user" and not user["superAdmin"]
    assert any(a["displayName"] == "目录调度员" and a["username"] == "directory-user"
               for a in call("overview", auth=admin)["accounts"])
    calls = directory.events["bind-reader"]
    call(sync, {}, current, 403)
    assert calls == directory.events["bind-reader"]
    call("logout", {}, current)
    passed("display update, real LDAP login, ordinary user denied sync before directory access")


def run(args):
    env = os.environ
    db = env["CW_DIRECTORY_DB"]
    if (not __debug__ or env.get("CW_SOAK") != "isolated"
            or not re.fullmatch("cw_identity_[a-f0-9]{12}",db)):
        raise SystemExit("Only run on a disposable local directory fixture without -O")
    jar = args.jar.resolve(strict=True)
    root = Path(env["JAVA_HOME"]) / "bin"
    child = {k:v for k,v in env.items() if k.upper() in {
        "PATH","JAVA_HOME","HOMEDRIVE","HOMEPATH","SYSTEMROOT","WINDIR","TEMP","TMP","USERNAME","USERPROFILE"}}
    evidence = {"jar_sha256":hashlib.sha256(jar.read_bytes()).hexdigest(),"passed":[]}
    with tempfile.TemporaryDirectory(prefix="cw-directory-",dir=args.temp) as directory:
        work = Path(directory).resolve()
        contexts, password = credentials(work, root / ("keytool.exe" if os.name=="nt" else "keytool"))
        peer = Directory(contexts)
        with listen(peer) as ldap_port:
            with socket.socket() as sock:
                sock.bind((HOST,0))
                port = sock.getsockname()[1]
            setup = secrets.token_hex(24)
            ldap = dict(enabled=True,url=f"ldaps://{HOST}:{ldap_port}",baseDn=BASE,
                        bindDn=READER,bindPassword=peer.reader,maxEntries=2)
            cfg = dict(CW_DB_URL=f"jdbc:postgresql://{HOST}:58487/{db}",CW_DB_USER=db,
                       CW_DB_PASSWORD=env["CW_DIRECTORY_DB_PASSWORD"],
                       CW_MFA_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
                       CW_SETUP_TOKEN=setup,CW_BIND=HOST,CW_PORT=port,
                       CW_CHAT_URL=f"https://{HOST}:1",CW_CHAT_KEY=secrets.token_hex(20),
                       CW_EMBED_URL=f"https://{HOST}:1",CW_EMBED_KEY=secrets.token_hex(20),
                       cw=dict(clients=[],federation=dict(ldap=ldap),
                               node=dict(roles="API,CONSOLE,RUN,INGEST,EVAL,WORKFLOW,OPERATIONS"),
                               rocket=dict(enabled=False),
                               redis=dict(host=HOST,port=58386,namespace=db,
                                          password=env["CW_DIRECTORY_REDIS_PASSWORD"])))
            (work/"application.yml").write_text(json.dumps(cfg),encoding="utf-8")
            (work/"tls.args").write_text("-Djavax.net.ssl.trustStore=trust.p12\n"
                "-Djavax.net.ssl.trustStoreType=PKCS12\n-Djavax.net.ssl.trustStorePassword="+password,
                encoding="ascii")
            cmd = [str(root/("java.exe" if os.name=="nt" else "java")), "@tls.args",
                   "-XX:TieredStopAtLevel=1","-XX:ActiveProcessorCount=2","-Xmx288m",
                   "-Duser.home="+str(work),"-jar",str(jar)]
            with (work/"app.log").open("wb") as log:
                app = subprocess.Popen(cmd,cwd=work,env=child,stdout=log,stderr=subprocess.STDOUT)
                try:
                    for _ in range(120):
                        if app.poll() is not None:
                            raise RuntimeError("isolated app failed to launch")
                        try:
                            with socket.create_connection((HOST,port),timeout=.25):
                                break
                        except OSError:
                            time.sleep(.5)
                    else:
                        raise TimeoutError("startup")
                    exercise(port,peer,setup,evidence["passed"])
                    assert app.poll() is None
                    evidence["complete"] = True
                finally:
                    app.terminate()
                    app.wait(15)
                    evidence.update(eventCounts=dict(peer.events),fixtureErrors=peer.errors)
                    args.report.write_text(json.dumps(evidence,indent=2)+"\n",encoding="utf8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar",type=Path,required=True)
    parser.add_argument("--temp",type=Path,required=True)
    parser.add_argument("--report",type=Path,required=True)
    run(parser.parse_args())
