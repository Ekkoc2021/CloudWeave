"""Read-only CI gate. Exit 0 passed, 1 blocked, 2 evidence unavailable. Never publishes."""
import argparse
import http.client
import json
import os
import sys
import uuid

from evaluation_gate import check, reader, normalize_origin


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ("candidate", "baseline", "suite", "release", "plan"):
        parser.add_argument("--"+field, type=uuid.UUID, required=True)
    fields = {k: str(v) for k, v in vars(parser.parse_args()).items()}
    try:
        origin, token = os.environ["CW_EVAL_ORIGIN"], os.environ["CW_EVAL_TOKEN"]
        read = reader(origin, token)
        if not check(read, fields["candidate"], fields["baseline"], fields["suite"], fields["release"]):
            print("BLOCKED original review")
            return 1
        connection, parts = normalize_origin(origin, token)
        client = connection(parts.hostname, parts.port, timeout=15)
        try:
            client.request("POST", "/admin/evaluations/admission", json.dumps(fields),
                           {"Authorization": "Bearer "+token, "Content-Type": "application/json"})
            result = client.getresponse()
            if result.status != 200:
                print("BLOCKED HTTP", result.status)
                return 2
            data = json.loads(result.read(65537))
        finally:
            client.close()
        if not (data["passed"] is True and data["blockers"] == []
                and 2 <= data["minimumRuns"] <= data["verifiedRuns"] <= 96):
            print("BLOCKED recurring evaluation")
            return 1
        print("PASS repeated LIVE review", data["verifiedRuns"], "runs")
        return 0
    except (KeyError, TypeError, ValueError, OSError, http.client.HTTPException):
        print("BLOCKED evidence unavailable", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
