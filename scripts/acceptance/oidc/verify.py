"""Local authorization-code provider and HTTPS OIDC integration for an EMPTY disposable DB.

Use Python 3.11+ with cryptography 45+, JDK 21, a fresh loopback PGVector database named
cw_oidc_<random> owned by the same dedicated role, CW_SOAK=isolated, CW_DB_PASSWORD
and CW_REDIS_PASSWORD for a disposable local Redis. No network other than loopback.
Run python -B verify.py --jar app.jar --java <java> --db cw_oidc_<id> --db-port <N> --redis-port <N>.
"""
import argparse
import base64
from datetime import datetime, timezone, timedelta
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
from ipaddress import ip_address
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlencode, parse_qs, urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.serialization import pkcs12
from cryptography.hazmat.primitives.asymmetric import rsa, padding
from cryptography.x509.oid import NameOID, ExtendedKeyUsageOID

HOST = "127.0.0.1"
CLIENT = "synthetic-oidc"
SUB = "synthetic-readonly-subject"


def text64(data):
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def digest(text):
    return text64(hashlib.sha256(text.encode()).digest())


def rsa_key():
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def tls(work, secret):
    """Fresh CA and TLS server certificate, trusted only by this Python process and its JVM."""
    now = datetime.now(timezone.utc)

    def issue(name, key, issuer, signer, ca):
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
        cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(issuer or subject)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now-timedelta(minutes=2)).not_valid_after(now+timedelta(hours=1))
                .add_extension(x509.BasicConstraints(ca=ca, path_length=0 if ca else None), True))
        cert = cert.add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), False)
        cert = cert.add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(signer.public_key()), False)
        cert = cert.add_extension(x509.KeyUsage(digital_signature=True,content_commitment=False,
            key_encipherment=not ca,data_encipherment=False,key_agreement=False,key_cert_sign=ca,
            crl_sign=ca,encipher_only=False,decipher_only=False),True)
        if not ca:
            cert = cert.add_extension(x509.SubjectAlternativeName([x509.IPAddress(ip_address(HOST))]), False)
            cert = cert.add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), False)
        return cert.sign(signer, hashes.SHA256())

    authority, server = rsa_key(), rsa_key()
    ca = issue("Local OIDC test CA", authority, None, authority, True)
    leaf = issue(HOST, server, ca.subject, authority, False)
    protection = ser.BestAvailableEncryption(secret.encode())
    (work/'trust.p12').write_bytes(pkcs12.serialize_java_truststore(
        [pkcs12.PKCS12Certificate(ca, b"local")], ser.NoEncryption()))
    (work/'server.p12').write_bytes(pkcs12.serialize_key_and_certificates(
        b'app', server, leaf, [ca], protection))
    (work/'server.pem').write_bytes(leaf.public_bytes(ser.Encoding.PEM) +
        server.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8, protection))
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(work/'server.pem', password=secret)
    client = ssl.create_default_context(cadata=ca.public_bytes(ser.Encoding.PEM).decode())
    return context, client


def fields(source):
    values = parse_qs(source, strict_parsing=True)
    assert all(len(q) == 1 for q in values.values())
    return {name: v[0] for name, v in values.items()}


class Provider(BaseHTTPRequestHandler):
    """One fixed local client and subject. Deliberately never logs a request URL or form."""
    def log_message(self, *args):
        pass

    def do_GET(self):
        url = urlsplit(self.path)
        data = fields(url.query)
        assert url.path == "/authorize"
        assert data["client_id"] == CLIENT and data["redirect_uri"] == self.server.redirect
        assert data["response_type"] == "code" and data["scope"] == "openid"
        assert data["code_challenge_method"] == "S256"
        assert all(re.fullmatch(r"[\w-]{43}", data[k]) for k in ["state", "nonce", "code_challenge"])
        code = secrets.token_urlsafe(32)
        self.server.codes[code] = data
        self.send_response(302)
        self.send_header("Location", self.server.redirect + "?" + urlencode(dict(code=code,state=data["state"])))
        self.end_headers()

    def do_POST(self):
        self.server.attempts += 1
        assert self.path == "/token"
        expected = "Basic " + base64.b64encode((CLIENT+":"+self.server.secret).encode()).decode()
        assert secrets.compare_digest(self.headers.get("Authorization",""), expected)
        size = int(self.headers["Content-Length"])
        assert 0 < size < 8192
        form = fields(self.rfile.read(size).decode())
        auth = self.server.codes.pop(form["code"])
        assert form["grant_type"] == "authorization_code" and form["redirect_uri"] == self.server.redirect
        assert secrets.compare_digest(digest(form["code_verifier"]), auth["code_challenge"])
        now = int(time.time())
        claims = dict(iss=self.server.issuer, sub=SUB, aud=CLIENT, iat=now, exp=now+120,
                      nonce=auth["nonce"] if not self.server.wrong_nonce else secrets.token_urlsafe(32))
        header = dict(alg="RS256", typ="JWT")
        data = ".".join(text64(json.dumps(part).encode()) for part in (header,claims))
        signature = self.server.signer.sign(data.encode(), padding.PKCS1v15(), hashes.SHA256())
        payload = json.dumps(dict(id_token=data+"."+text64(signature))).encode()
        self.send_response(200)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


def start_app(args, work, provider, port, secret, setup, log):
    env = {k:v for k,v in os.environ.items() if k.upper() in {
        'PATH','SYSTEMROOT','WINDIR','TEMP','TMP','LANG','COMSPEC','JAVA_HOME'}}
    oidc = dict(enabled=True, issuer=provider.issuer, authorizationUri=provider.issuer+"/authorize",
                tokenUri=provider.issuer+"/token", redirectUri=provider.redirect,
                clientId=CLIENT, clientSecret=provider.secret,
                publicKey=provider.signer.public_key().public_bytes(ser.Encoding.PEM,
                    ser.PublicFormat.SubjectPublicKeyInfo).decode("ascii"))
    cfg = {"server":{"ssl":{"enabled":True, "key-store":(work/'server.p12').as_uri(),
                            "key-store-type":"PKCS12", "key-store-password":secret}},
           "cw":{"federation":{"oidc":oidc},
                 "node":{"roles":"CONSOLE,API,RUN,EVAL,INGEST,WORKFLOW,OPERATIONS"},
                 "redis":{"host":HOST, "port":args.redis_port, "password":os.environ["CW_REDIS_PASSWORD"],
                          "namespace":args.db, "ingress-qps":60},
                 "rocket":{"enabled":False}}}
    env.update(CW_BIND=HOST,CW_PORT=str(port),CW_SETUP_TOKEN=setup,
               CW_DB_URL=f"jdbc:postgresql://{HOST}:{args.db_port}/{args.db}",
               CW_DB_USER=args.db,CW_DB_PASSWORD=os.environ["CW_DB_PASSWORD"],
               CW_ADMIN_TOKEN=secrets.token_hex(32),CW_USER_TOKEN=secrets.token_hex(32),
               CW_SECOND_TOKEN=secrets.token_hex(32),CW_CLUSTER_NAMESPACE=args.db,
               CW_CHAT_URL=provider.issuer,CW_EMBED_URL=provider.issuer,
               CW_CHAT_KEY="",CW_EMBED_KEY="",SPRING_APPLICATION_JSON=json.dumps(cfg),
               SPRING_FLYWAY_ENABLED='true')
    cmd = [args.java, '-Xms48m','-Xmx256m','-XX:ActiveProcessorCount=2','-XX:TieredStopAtLevel=1',
           '-Duser.home='+str(work),'-Dfile.encoding=UTF-8','-Djavax.net.ssl.trustStore='+str(work/'trust.p12'),
           '-Djavax.net.ssl.trustStoreType=PKCS12','-jar',str(args.jar.resolve())]
    return subprocess.Popen(cmd,cwd=work,env=env,stdout=log,stderr=subprocess.STDOUT,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW",0))


def verify(app, port, provider, ctx, setup):
    def call(path, data=None, token=None, expect=(200,)):
        headers = {'Content-Type':'application/json'}
        if token:
            headers['Authorization']='Bearer '+token
        conn = http.client.HTTPSConnection(HOST, port, context=ctx, timeout=10)
        try:
            conn.request('GET' if data is None else 'POST', path,
                         None if data is None else json.dumps(data).encode(), headers)
            res=conn.getresponse()
            raw=res.read()
            if res.status not in expect:
                raise AssertionError((path.partition('?')[0], res.status, expect))
            if path.startswith('/?'):
                assert 'text/html' in res.getheader('Content-Type', '')
                return
            return json.loads(raw) if raw else {}
        finally:
            conn.close()

    def authorize():
        binding=secrets.token_urlsafe(32)
        url=urlsplit(call('/identity/oidc/start',dict(binding=binding))['url'])
        assert url.scheme=='https' and url.hostname==HOST and url.port==provider.server_port
        assert url.path=='/authorize'
        conn=http.client.HTTPSConnection(HOST,provider.server_port,context=ctx,timeout=6)
        try:
            conn.request('GET',url.path+'?'+url.query)
            reply=conn.getresponse()
            assert reply.status==302
            location=reply.getheader('Location')
            assert location.startswith(provider.redirect+'?')
            query=urlsplit(location).query
            params=fields(query)
            assert params['state']==fields(url.query)['state'] and set(params)=={'state','code'}
            call('/?'+query)
            return dict(params,binding=binding)
        finally:
            conn.close()

    until=time.monotonic()+80
    while time.monotonic()<until:
        if app.poll() is not None:
            raise RuntimeError('Application startup failed')
        try:
            result=call('/identity/status')
            break
        except (ConnectionError, TimeoutError):
            time.sleep(.25)
    else:
        raise TimeoutError('Application did not start')
    assert not result['initialized'] and result['setupEnabled']
    password=secrets.token_hex(20)
    root=dict(username='primary',password=password)
    call('/identity/setup',dict(root,displayName='合成管理员',setupToken=setup))
    assert call('/identity/status')['oidcEnabled']
    admin=call('/identity/login',root)['token']
    callback='/identity/oidc/callback'
    first=call(callback,authorize())
    assert set(first)=={'unboundSubject'}
    assert first['unboundSubject']==HOST+':'+digest(provider.issuer+'\0'+SUB)
    print('PASS HTTPS authorization, RS256, S256 and issuer-scoped unbound subject',flush=True)

    def save(resource,body):
        return call('/identity/admin/'+resource,dict(body,version=0),admin)

    name='ticket-user'
    save('account',dict(username=name,displayName='测试专线成员',oidcSubject=first['unboundSubject'],
                        enabled=True,superAdmin=False))
    save('tenant', dict(key='synthetic',name='合成运营商',enabled=True))
    project='local-tickets'
    save('project',dict(key=project,name='合成专线',tenant='synthetic',enabled=True))
    save('role',dict(project=project,key='member',name='查看者',baseRole='VIEWER',maxInFlight=2,
                     rights=dict(agents=[],objects=[],documents=[])))
    save('grant',dict(project=project,username=name,role='member',enabled=True))
    code=authorize()
    call(callback,dict(code,binding=secrets.token_urlsafe(32)),expect=(401,))
    assert provider.attempts==1
    result=call(callback,code)
    assert result['username']==name and not result['superAdmin']
    assert provider.attempts==2
    assert call(callback,code,expect=(401,))['code']=='FEDERATION_DENIED'
    assert provider.attempts==2
    print('PASS wrong binding rejected, bound login OK, one-time state replay HTTP 401 before exchange',flush=True)
    session=result['token']
    assert call('/identity/overview',token=session)['me']['username']==name
    project_token=call('/identity/enter',dict(project=project),session)['token']
    info=call('/v1/me',token=project_token)
    assert info['role']=='VIEWER' and info['project']==project
    call('/admin/agents',token=project_token,expect=(403,))
    call('/identity/logout',{},session)
    call('/identity/overview',token=session,expect=(401,403))
    call('/v1/me',token=project_token,expect=(401,403))
    print('PASS VIEWER project, 403 admin access, session and project credential revoked',flush=True)

    provider.wrong_nonce=True
    code=authorize()
    for _ in range(2):
        assert call(callback,code,expect=(401,))['code']=='FEDERATION_DENIED'
    assert provider.attempts==3 and not provider.codes
    print('PASS wrong nonce and its replay rejected, 3 TLS token exchanges in total',flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java',required=True)
    parser.add_argument('--jar',required=True,type=Path)
    parser.add_argument('--db',required=True)
    parser.add_argument('--db-port',required=True,type=int)
    parser.add_argument('--redis-port',required=True,type=int)
    args=parser.parse_args()
    if not __debug__ or os.getenv('CW_SOAK')!='isolated' or not re.fullmatch('cw_oidc_[a-z0-9]{6,24}',args.db):
        raise SystemExit("Fresh isolated OIDC lab required")
    if not args.jar.is_file() or not 0<args.db_port<65536 or not 0<args.redis_port<65536:
        raise SystemExit("Check local ports and jar")
    with tempfile.TemporaryDirectory(dir=Path.cwd()) as path:
        work=Path(path)
        secret=secrets.token_hex(24)
        setup=secrets.token_urlsafe(32)
        context,client=tls(work,secret)
        with HTTPServer((HOST,0),Provider) as server:
            server.socket=context.wrap_socket(server.socket,server_side=True)
            server.secret=secrets.token_urlsafe(32)
            server.signer=rsa_key()
            server.issuer=f'https://{HOST}:{server.server_port}'
            with socket.socket() as probe:
                probe.bind((HOST,0))
                port=probe.getsockname()[1]
            server.redirect=f'https://{HOST}:{port}/'
            server.wrong_nonce=False
            server.codes={}
            server.attempts=0
            thread=threading.Thread(target=server.serve_forever,daemon=True)
            thread.start()
            with (work/'app.log').open('w+b') as log:
                app=start_app(args,work,server,port,secret,setup,log)
                try:
                    verify(app,port,server,client,setup)
                except Exception:
                    log.seek(0)
                    issues=re.findall(r'(?:Caused by: )([\w.]+)',log.read().decode('utf8','ignore'))
                    if issues:
                        print('Application exceptions:',issues[-6:])
                    raise
                finally:
                    if app.poll() is None:
                        app.terminate()
                        app.wait(timeout=20)
                    server.shutdown()
                    thread.join(5)


if __name__=="__main__":
    main()
