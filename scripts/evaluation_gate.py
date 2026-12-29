"""Read-only release check. Exit 0 only for an explicitly reviewed LIVE comparison."""
import argparse
import http.client
import json
import os
import sys
import uuid
from urllib.parse import urlsplit


def check(read, candidate, baseline, suite, release):
    if candidate == baseline:
        return False
    detail = read("/jobs/" + candidate)
    job = detail["job"]
    if (job["id"] != candidate or job["status"] != "COMPLETED" or job["mode"] != "LIVE"
            or job["suiteId"] != suite or job["releaseId"] != release
            or not 0 < job["total"] == job["done"] == len(detail["samples"])
            or detail["report"]["passed"] is not True):
        return False
    decisions = [r["decision"] for r in detail["reviews"] if r["baseline"] == baseline]
    if decisions != ["ACCEPT"]:
        return False
    # The server rechecks access, suite policy, judge release, paired scores and limits.
    paired = read("/jobs/" + candidate + "/compare?baseline=" + baseline)
    return paired["passed"] is True and paired["alerts"] == []


def normalize_origin(origin, token):
    parts = urlsplit(origin)
    if (not parts.hostname or parts.username is not None or parts.password is not None
            or parts.path not in ("", "/") or parts.query or parts.fragment or not token):
        raise ValueError("origin or credentials")
    if parts.scheme == "https":
        connection = http.client.HTTPSConnection
    elif (parts.scheme == "http" and parts.hostname == "127.0.0.1"
          and os.getenv("CW_SOAK") == "isolated"):
        connection = http.client.HTTPConnection
    else:
        raise ValueError("HTTPS required")

    return connection, parts


def reader(origin, token):
    connection, parts = normalize_origin(origin, token)

    def read(path):
        client = connection(parts.hostname, parts.port, timeout=15)
        try:
            client.request("GET", "/admin/evaluations" + path,
                           headers={"Authorization": "Bearer " + token})
            response = client.getresponse()
            if response.status != 200:
                raise ValueError("unexpected HTTP status")
            limit = 8 * 1024 * 1024
            data = response.read(limit + 1)
            if len(data) > limit:
                raise ValueError("oversize evidence")
            return json.loads(data)
        finally:
            client.close()
    return read


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("candidate", "baseline", "suite", "release"):
        parser.add_argument("--" + key, type=uuid.UUID, required=True)
    args = parser.parse_args()
    try:
        read = reader(os.environ["CW_EVAL_ORIGIN"], os.environ["CW_EVAL_TOKEN"])
        passed = check(read, *(str(x) for x in (args.candidate, args.baseline, args.suite, args.release)))
    except (KeyError, TypeError, ValueError, OSError, http.client.HTTPException):
        print("BLOCKED: unable to verify evaluation evidence", file=sys.stderr)
        return 2
    print("PASS: evaluated release" if passed else "BLOCKED: live acceptance criteria not met")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
