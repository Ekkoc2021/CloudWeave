"""Short-lived test roots. Only the child JVM gets this trust store."""
from datetime import datetime, timedelta, timezone
from ipaddress import ip_address
import os
import secrets
import ssl
import subprocess

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID, ExtendedKeyUsageOID


def issue(name, issuer=None, address=None):
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(issuer[0].subject if issuer else subject)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5))
            .not_valid_after(now + timedelta(hours=2))
            .add_extension(x509.BasicConstraints(ca=not issuer, path_length=None), critical=True))
    if address:
        cert = (cert.add_extension(x509.SubjectAlternativeName(
            [x509.IPAddress(ip_address(address))]), critical=False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False))
    return cert.sign(issuer[1] if issuer else key, hashes.SHA256()), key


def credentials(folder, keytool):
    encoding = serialization.Encoding.PEM
    trusted = issue("CW temporary directory CA")
    (folder / "ca.pem").write_bytes(trusted[0].public_bytes(encoding))
    password = secrets.token_hex(24)
    subprocess.run([str(keytool), "-importcert", "-alias", "isolated-ca", "-file", "ca.pem",
                    "-keystore", "trust.p12", "-storetype", "PKCS12", "-noprompt",
                    "-storepass:env", "CW_DIRECTORY_TEST_PASS"], check=True,
                   cwd=folder, capture_output=True,
                   env=dict(os.environ, CW_DIRECTORY_TEST_PASS=password))
    contexts = {}
    for mode, ca, ip in (("valid", trusted, "127.0.0.1"),
                         ("wrong-san", trusted, "127.0.0.2"),
                         ("untrusted", issue("Untrusted fixture CA"), "127.0.0.1")):
        cert, key = issue("test-directory.invalid", ca, ip)
        path = folder / "leaf.pem"
        path.write_bytes(cert.public_bytes(encoding) + ca[0].public_bytes(encoding)
                         + key.private_bytes(encoding, serialization.PrivateFormat.PKCS8,
                                             serialization.NoEncryption()))
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(path)
        path.unlink()
        contexts[mode] = ctx
    return contexts, password
