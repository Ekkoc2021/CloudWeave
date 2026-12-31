"""After the synthetic compensation run, check read markers and workflow decision history."""
import os
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from smoke import BASE, OTHER, request

if not __debug__ or BASE != "http://127.0.0.1:58900" or os.getenv("CW_FUNCTIONAL_ONLY") != "1":
    raise SystemExit("Only for an isolated synthetic line-a")
assert request("/v1/me")["project"] == "line-a"
read = "/v1/inbox/messages/read-all"
request(read, {"through": 0}, status=400)
request(read, {})
assert request(read, {})["updated"] == 0
print("PASS mark-all validation and replay")
row = next(item for item in request("/admin/dispatches") if item["state"] == "COMPENSATED")
path = "/admin/dispatches/" + row["id"] + "/decisions"
history = request(path)
assert isinstance(history, list)
print("PASS compensation decisions", len(history))
