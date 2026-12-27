"""Isolated test only. Requires the two HTTP fixtures, test-resilience.json and fixture reranking."""
from access_check import ADMIN, OTHER, VIEWER, TAG, MEMBERS, profile, scope, rotate, save, start, finish
from resilience_check import app, model, policy
from smoke import request
from time import sleep
import uuid
import json
import urllib.request
import urllib.error
from smoke import BASE


def config(mode="HYBRID", **changes):
    return {**dict(name=mode, mode=mode, additionalBases=[], recallK=20, candidateK=10,
                   minSimilarity=.48, vectorWeight=1, minRerank=0, rerankFallback=False,
                   headTail=True, summaryChars=128, hotSeconds=0), **changes}


def plan(key, settings, rev=0, enabled=True, **kwargs):
    return request("/admin/retrieval/"+key, dict(expectedRevision=rev, config=settings, enabled=enabled), "PUT", **kwargs)


def search(kb, ref, q, limit=3, **kwargs):
    return request("/v1/knowledge-bases/"+kb+"/search", dict(query=q, topK=limit, retrievalRef=ref), **kwargs)


def put(kb, key, text, embed=None, **kwargs):
    return request("/admin/knowledge-bases/"+kb+"/documents/"+key,
                   dict(title=key, text=text, embeddingRef=embed), "PUT", **kwargs)


def upload(path, content, fields, expected, filename="test.txt", token=ADMIN):
    marker = uuid.uuid4().hex
    body = b""
    for k, v in fields.items():
        body += ('--'+marker+'\r\nContent-Disposition: form-data; name="'+k+'"\r\n\r\n'+str(v)+'\r\n').encode()
    body += ('--'+marker+'\r\nContent-Disposition: form-data; name="file"; filename="'+filename+
             '"\r\nContent-Type: application/octet-stream\r\n\r\n').encode()+content+('\r\n--'+marker+'--\r\n').encode()
    req = urllib.request.Request(BASE+"/admin/knowledge-bases/"+path, body,
            headers={"Authorization":"Bearer "+token,"Content-Type":"multipart/form-data; boundary="+marker})
    try:
        res = urllib.request.urlopen(req, timeout=15)
    except urllib.error.HTTPError as err:
        res = err
    with res:
        assert res.status == expected, (path, res.status)
        return json.load(res)


def wait_job(receipt):
    for _ in range(100):
        row = next(r for r in request("/admin/knowledge-bases/jobs") if r["id"] == receipt["id"])
        if row["state"] in ("DONE", "FAILED"):
            return row
        sleep(.2)
    raise AssertionError("job deadline")


def main():
    main, aux = "manual-"+TAG, "schedule-"+TAG
    vector = model("index-only")
    chat = model("ok")
    put(main, "one", "INDEX_MARK common line PREFERRED", vector)
    put(main, "hidden", "INDEX_MARK common HIDDEN_CONTENT", vector)
    put(aux, "two", "INDEX_MARK common second", vector)
    key = "rank-"+TAG
    cfg = config("RERANK", additionalBases=[aux], hotSeconds=120, rerankFallback=True)
    plan(key, cfg, token=VIEWER, status=403)
    for invalid in [dict(recallK=2), dict(minRerank=.2), dict(summaryChars=2), dict(vectorWeight=0),
                    dict(additionalBases=[aux, aux])]:
        plan(key, {**cfg, **invalid}, status=400)
    plan(key, cfg)
    plan(key, cfg, status=409)
    search(main, key+"@1", "INDEX_MARK", token=OTHER, status=404)
    search(main, key+"@1", "INDEX_MARK", limit=11, status=400)
    ref = key+"@1"
    appkey = app("rag", chat, policy("fallback", keywordFallback=True), mode="RAG", knowledgeBase=main, retrievalRef=ref)
    user = MEMBERS+"/rag-"+TAG
    save(user, profile(scope([appkey], [main+"/one", aux+"/two"])))
    reader = rotate(user)
    limited = MEMBERS+"/limited-"+TAG
    save(limited, profile(scope([appkey], [main+"/one"])))
    missing = rotate(limited)
    assert not request("/v1/agents", token=missing)["items"]
    search(main, ref, "INDEX_MARK", token=missing, status=404)
    start(missing, appkey, status=404)
    for n in range(3):
        page = search(main, ref, "INDEX_MARK SCOPED", token=reader)
        assert page["trace"]["hot"] == (n == 2), page["trace"]
        assert [r["documentKey"] for r in page["items"]] == ["one", "two"]
    assert not search(main, ref, "INDEX_MARK", token=ADMIN)["trace"]["hot"]
    print("PASS profile validation, optimistic version, multi-KB ACL before rank, hot on third identical request")
    for text, status, expected in [("DENIED", 502, "RERANK_REJECTED"), ("INVALID", 502, "RERANK_PROTOCOL")]:
        problem = search(main, ref, "INDEX_MARK "+text, status=status)
        assert problem["code"] == expected, problem["code"]
    for _ in range(3):
        degraded = search(main, ref, "INDEX_MARK OUTAGE")
        assert degraded["trace"]["fallbacks"] == ["RRF_ONLY"] and not degraded["trace"]["hot"]
    plan(key, {**cfg, "rerankFallback":False, "minRerank":.99}, 1)
    assert not search(main, key+"@2", "INDEX_MARK")["items"]
    search(main, key+"@2", "INDEX_MARK OUTAGE", status=503)
    plan(key, config("KEYWORD"), 2)
    keyword = search(main, key+"@3", "common")
    assert keyword["trace"]["embeddings"] == 0 and len(keyword["items"]) == 2
    plan(key, config("VECTOR"), 3)
    search(main, key+"@4", "common", status=503)
    run = finish(reader, start(reader, appkey, "common OUTAGE"))
    outcomes = [r["outcome"] for r in request("/admin/policies/attempts?runId="+run["runId"])]
    assert "KEYWORD_ONLY" in outcomes and "RRF_ONLY" in outcomes, outcomes
    print("PASS strict rejection, score gate, uncached transient fallback, dual fallback traces, pinned release")
    hit = finish(reader, start(reader, appkey, "INDEX_MARK SCOPED"))
    source = "/v1/sources/"+hit["citations"][0]["sourceId"]
    request(source, token=reader)
    endpoint = "/admin/knowledge-bases/"+main+"/documents/one?revision="
    request(endpoint+"2", method="DELETE", status=409)
    request(endpoint+"1", method="DELETE", token=reader, status=403)
    request(endpoint+"1", method="DELETE", status=204)
    request(source, token=reader, status=404)
    request("/v1/runs/"+hit["runId"], token=reader, status=404)
    request("/v1/runs/"+hit["runId"]+"/events", token=reader, status=404)
    after = search(main, ref, "INDEX_MARK SCOPED", token=reader)
    assert not after["trace"]["hot"] and [r["documentKey"] for r in after["items"]]==["two"]
    plan(key, config(), 4, enabled=False)
    start(reader, appkey, status=409)
    assert not request("/v1/agents",token=reader)["items"]
    print("PASS revision check, delete invalidates source/history/SSE and cache, disable all plan versions")
    opts = dict(chunkSize=250, overlap=30, title="demo", embeddingRef=vector)
    sample = b"INDEX_MARK data "*42
    preview = upload("preview", sample, opts, 200)
    assert len(preview) >= 3
    upload("preview", sample, opts, 403, token=VIEWER)
    upload("preview", sample, opts, 400, filename="bad.exe")
    upload("preview", sample, {**opts, "overlap":150}, 400)
    path = aux+"/documents/queued/jobs"
    success = wait_job(upload(path, sample, opts, 202))
    assert success["state"] == "DONE" and success["chunks"] == len(preview), success
    bad = wait_job(upload(path, b"invalid", opts, 202, filename="bad.pdf"))
    assert bad["state"] == "FAILED"
    assert any(r["key"]=="queued" and r["chunks"]==len(preview) for r in request("/admin/knowledge-bases/documents"))
    assert not request("/admin/knowledge-bases/jobs", token=OTHER)
    print("PASS preview, overlap, durable ingest, parser failure leaves previous document intact, job isolation")
    # Both channels have equal scores. A new chunk UUID must not change the order.
    ties = "stable-"+TAG
    stable = "constant-"+TAG
    plan(stable, config("HYBRID"))
    for keys in [("zulu", "alpha"), ("alpha", "zulu")]:
        for doc in keys:
            put(ties, doc, "INDEX_MARK tie", vector)
        records = search(ties, stable+"@1", "INDEX_MARK tie")["items"]
        assert [r["documentKey"] for r in records] == ["alpha", "zulu"]
    # A later, invalid document should never replace a valid revision.
    conflict = wait_job(upload(path, b"no embedding available", opts, 202))
    assert conflict["state"] == "FAILED" and conflict["failure"] == "EMBEDDING_FAILED"
    assert any(r["key"]=="queued" and r["chunks"]==len(preview) for r in request("/admin/knowledge-bases/documents"))
    print("PASS rank stable across rebuild, embedding failure leaves active revision intact")
    # A long job cannot replace a newer write, even if that write lands before the worker starts.
    slow = wait_for_conflict(aux, path, opts, vector)
    assert slow["state"] == "FAILED" and slow["failure"] == "CONFLICT", slow
    print("PASS active job rejects duplicates and cannot overwrite a newer write")


def wait_for_conflict(kb, path, opts, vector):
    slow = upload(path, b"INDEX_MARK draft "*600, opts, 202)
    upload(path, b"INDEX_MARK duplicate", opts, 409)
    latest = put(kb, "queued", "INDEX_MARK final", vector)
    finished = wait_job(slow)
    active = next(r for r in request("/admin/knowledge-bases/documents") if r["kb"] == kb and r["key"] == "queued")
    assert active["revision"] == latest["revision"] and active["chunks"] == 1
    return finished


if __name__ == "__main__":
    main()
