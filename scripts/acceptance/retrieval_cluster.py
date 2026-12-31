"""Two real API processes. Warm each node separately, then withdraw a source via the console."""
import argparse
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from access_check import MEMBERS, profile, rotate, save, scope
from retrieval_check import config, model, plan, put
from smoke import TAG, request
from replicas import at, local_environment


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("peers", nargs=2, type=int)
    args = parser.parse_args()
    port, credentials = local_environment()
    assert len(set([port, *args.peers])) == 3
    kb = "cold-" + TAG
    vector = model("index-only")
    put(kb, "one", "INDEX_MARK PREFERRED first", vector)
    put(kb, "two", "INDEX_MARK second", vector)
    put(kb, "hidden", "INDEX_MARK HIDDEN_CONTENT", vector)
    plan(kb, config("RERANK", hotSeconds=120))
    member = MEMBERS + "/limited-" + TAG
    save(member, profile(scope(docs=[kb + "/one", kb + "/two"])))
    user = rotate(member)
    apis = [at(peer, (user, None, credentials[2])) for peer in args.peers]
    path = "/v1/knowledge-bases/" + kb + "/search"
    body = dict(query="INDEX_MARK SCOPED", topK=3, retrievalRef=kb + "@1")
    for hit in (False, False, True):
        for api in apis:
            page = api.request(path, body)
            assert page["trace"]["hot"] == hit
            assert [r["documentKey"] for r in page["items"]] == ["one", "two"]
    request("/admin/knowledge-bases/" + kb + "/documents/one?revision=1",
            method="DELETE", status=204)
    for api in apis:
        page = api.request(path, body)
        assert not page["trace"]["hot"]
        assert [r["documentKey"] for r in page["items"]] == ["two"]
        api.request(path, body, expected=(404,), other=True)
    print("PASS A/B both cold, cold, hot; withdrawn source absent on both; ACL before rerank")


if __name__ == "__main__":
    main()
