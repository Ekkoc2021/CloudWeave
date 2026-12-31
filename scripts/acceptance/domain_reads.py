"""Read-only supplementary domain routes in the isolated seven-service lab."""
from http.client import HTTPConnection
import os
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from smoke import BASE, request

if not __debug__ or BASE != "http://127.0.0.1:58900" or os.getenv("CW_FUNCTIONAL_ONLY") != "1":
    raise SystemExit("Isolated local domain acceptance only")
for resource in ("governance/versions", "governance/windows", "http-tools", "instance/runtime",
                 "policies/circuits", "workflows"):
    result = request("/admin/" + resource)
    assert isinstance(result, (dict, list)), resource
    print("PASS", resource)

gateway = HTTPConnection("127.0.0.1", 58900, timeout=10)
try:
    gateway.request("GET", "/learn/learn.html")
    response = gateway.getresponse()
    assert response.status == 200 and b"<html" in response.read().lower()
    print("PASS learning page")
finally:
    gateway.close()
