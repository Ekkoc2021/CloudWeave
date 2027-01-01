"""Observe both HTTP readiness and Nacos membership without stopping instances or exposing credentials."""
from argparse import ArgumentParser
from http.client import HTTPConnection
from pathlib import Path
import socket
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "deploy/domains/local"))
import run
from local_replicas import discovered


def ready(port):
    con = HTTPConnection("127.0.0.1", port, timeout=2)
    try:
        con.request("GET", "/actuator/health/readiness")
        response = con.getresponse()
        return response.status == 200
    except OSError:
        return False
    finally:
        con.close()


def closed(port):
    try:
        # Windows can take >1s to report WSAECONNREFUSED. A timeout alone proves nothing.
        with socket.create_connection(("127.0.0.1", port), timeout=4):
            return False
    except ConnectionRefusedError:
        return True
    except OSError:
        return False


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--retired", action="append", default=[], choices=["runtime", "model"])
    args = parser.parse_args()
    setup = run.settings(args.config)
    expected = {}
    absent = []
    for service in ("runtime", "model"):
        http, tri = run.PORTS[service]
        expected[service] = [tri]
        if service in args.retired:
            absent.extend((http + 20, tri + 20))
        else:
            expected[service].append(tri + 20)
    start = time.monotonic()
    while time.monotonic() - start < 70:
        if (all(ready(tri - 10) for ports in expected.values() for tri in ports)
                and all(closed(p) for p in absent)
                and discovered(setup.nacos, setup.deps["Nacos"], expected)):
            print("PASS HTTP readiness, healthy Triple registrations", expected, "closed", absent)
            return
        time.sleep(1)
    raise SystemExit("HTTP listeners or healthy Nacos membership did not converge")


if __name__ == "__main__":
    main()
