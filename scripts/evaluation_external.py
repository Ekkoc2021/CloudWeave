"""Pull responses from a trusted, operator-configured endpoint. Never sends labels or imports code."""
import argparse
import concurrent.futures
import http.client
import json
import os
import re
import sys
import time
import uuid
from urllib.parse import urlsplit

LIMIT = 1024 * 1024
LABEL = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
FIELDS = ("sources", "contexts", "tools", "skills", "memories", "observations")


def require(ok):
    if not ok:
        raise ValueError("invalid input")


def unique(pairs):
    obj = dict(pairs)
    require(len(obj) == len(pairs))
    return obj


def decode(raw):
    require(len(raw) <= LIMIT)
    data = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique,
                      parse_constant=lambda value: require(False))
    require(type(data) is dict)
    return data


def manifest(raw):
    data = decode(raw)
    require(set(data) == {"suiteId", "cases"} and type(data["cases"]) is list)
    require(1 <= len(data["cases"]) <= 100)
    data["suiteId"] = str(uuid.UUID(data["suiteId"]))
    seen = set()
    for case in data["cases"]:
        require(type(case) is dict and set(case) == {"id", "message", "inputs"})
        require(LABEL.fullmatch(case["id"]) and case["id"] not in seen)
        seen.add(case["id"])
        require(type(case["message"]) is str and 0 < len(case["message"].strip()) <= 2000)
        inputs = case["inputs"]
        require(type(inputs) is dict and len(inputs) <= 32)
        for name, value in inputs.items():
            require(re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]{0,47}", name))
            require(type(value) is str and len(value) <= 512)
    return data


def endpoint(origin, token):
    # Neither a question nor a model response can modify the destination or redirect the request.
    parts = urlsplit(origin)
    require(parts.hostname and parts.username is None and parts.password is None and
            not parts.query and not parts.fragment and parts.path.startswith("/") and
            parts.path.isascii() and not parts.path.startswith("//") and
            not re.search(r"[\s\\]", origin) and parts.port != 0)
    if parts.scheme == "https":
        require(token and re.fullmatch(r"[!-~]{1,4096}", token))
        return http.client.HTTPSConnection, parts
    require(parts.scheme == "http" and parts.hostname == "127.0.0.1"
            and not token and os.getenv("CW_SOAK") == "isolated")
    return http.client.HTTPConnection, parts


def request_body(case, cfg):
    if cfg.adapter == "HTTP_JSON":
        return {"message": case["message"], "inputs": case["inputs"]}
    require(not case["inputs"])
    return dict(model=cfg.model, messages=[dict(role="user", content=case["message"])],
                stream=False, max_tokens=cfg.max_tokens)


def integer(value, maximum):
    require(value is None or type(value) is int and 0 <= value <= maximum)
    return value


def observation(raw, cfg):
    if cfg.adapter == "HTTP_JSON":
        require(raw.get("status", "completed") == "completed")
        answer, abstained = raw["answer"], raw["abstained"]
        tokens, cost = raw.get("tokens"), raw.get("costNano")
        extras = {k: raw[k] for k in FIELDS if k in raw and raw[k] is not None}
        for key, values in extras.items():
            if key == "observations":
                require(type(values) is dict and set(values) <= {"memory", "mcp"})
                continue
            require(type(values) is list and len(values) <= 32 and
                    all(type(s) is str and s.strip() and len(s) <= (4000 if key == "contexts" else 512)
                        for s in values))
        require(not extras.get("contexts") or len(extras["contexts"]) == len(extras.get("sources", [])))
    else:
        choice = raw["choices"][0]
        require(choice.get("finish_reason") == "stop" and not choice["message"].get("tool_calls"))
        answer = choice["message"]["content"]
        abstained = answer.strip() == cfg.refusal
        tokens = (raw.get("usage") or {}).get("total_tokens")
        cost, extras = None, {}
    require(type(answer) is str and answer.strip() and len(answer) <= 16000 and "\0" not in answer)
    require(type(abstained) is bool)
    integer(tokens, 10**9)
    integer(cost, 9 * 10**15)
    return (dict(answer=answer, abstained=abstained, tokens=tokens or 0, costNano=cost or 0,
                 status="completed", **extras), tokens is not None, cost is not None)


def collect(data, cfg, origin, token):
    transport, parts = endpoint(origin, token)
    require(LABEL.fullmatch(cfg.alias) and LABEL.fullmatch(cfg.revision))
    require(1 <= cfg.parallel <= 8 and 1 <= cfg.timeout <= 120 and 1 <= cfg.max_tokens <= 4096)
    require(cfg.adapter in {"HTTP_JSON", "OPENAI_CHAT"})
    if cfg.adapter == "OPENAI_CHAT":
        require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9./:_-]{0,126}", cfg.model))
        require(cfg.refusal.strip() == cfg.refusal and 0 < len(cfg.refusal) <= 128)
    payloads = [(q["id"], json.dumps(request_body(q, cfg)).encode()) for q in data["cases"]]

    def one(pair):
        item, payload = pair
        start = time.monotonic()
        client = transport(parts.hostname, parts.port, timeout=cfg.timeout)
        try:
            headers = {"Content-Type": "application/json", "Accept": "application/json",
                       "Idempotency-Key": uuid.uuid4().hex}
            if token:
                headers["Authorization"] = "Bearer " + token
            client.request("POST", parts.path, payload, headers)
            response = client.getresponse()
            require(response.status == 200 and response.headers.get_content_type() == "application/json")
            raw = bytearray()
            while len(raw) <= LIMIT:
                left = cfg.timeout - (time.monotonic() - start)
                require(left > 0)
                if client.sock:
                    client.sock.settimeout(left)
                chunk = response.read1(65536)
                if not chunk:
                    break
                raw.extend(chunk)
            trace, tokens, cost = observation(decode(bytes(raw)), cfg)
            require(time.monotonic() - start <= cfg.timeout)
        except (OSError, http.client.HTTPException, ValueError, TypeError, KeyError,
                IndexError, AttributeError, RecursionError):
            trace = dict(answer="", abstained=False, tokens=0, costNano=0, status="failed")
            tokens = cost = False
        finally:
            client.close()
        trace.update(id=item, latencyMs=round((time.monotonic() - start)*1000))
        return trace, tokens, cost

    with concurrent.futures.ThreadPoolExecutor(max_workers=cfg.parallel) as pool:
        rows = list(pool.map(one, payloads))
    return dict(suiteId=data["suiteId"], traces=[row[0] for row in rows],
                external=dict(alias=cfg.alias, revision=cfg.revision, adapter=cfg.adapter,
                              tokensKnown=all(r[1] for r in rows), costKnown=all(r[2] for r in rows)))


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("manifest")
    cli.add_argument("output")
    cli.add_argument("--adapter", choices=["HTTP_JSON", "OPENAI_CHAT"], required=True)
    cli.add_argument("--alias", required=True)
    cli.add_argument("--revision", required=True)
    cli.add_argument("--model", default="")
    cli.add_argument("--refusal", default="INSUFFICIENT_EVIDENCE")
    cli.add_argument("--parallel", type=int, default=1)
    cli.add_argument("--timeout", type=int, default=45)
    cli.add_argument("--max-tokens", type=int, default=512)
    cli.add_argument("--allow-send", action="store_true", required=True)
    args = cli.parse_args()
    try:
        with open(args.manifest, "rb") as source:
            data = manifest(source.read(LIMIT + 1))
        # Reserve a fresh path before incurring costs. Never overwrite evidence from an earlier run.
        with os.fdopen(os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as out:
            result = collect(data, args, os.environ["CW_EXTERNAL_URL"], os.getenv("CW_EXTERNAL_TOKEN"))
            raw = json.dumps(result, ensure_ascii=False, allow_nan=False).encode()
            out.write(raw)
        failures = sum(row["status"] == "failed" for row in result["traces"])
        print("observations", len(result["traces"]), "failures", failures)
        if len(raw) > LIMIT - 512:
            print("Report exceeds import limit. Use smaller suites.", file=sys.stderr)
            return 2
        return 1 if failures else 0
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        print("Check manifest, trusted endpoint, model, limits and new output path.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
