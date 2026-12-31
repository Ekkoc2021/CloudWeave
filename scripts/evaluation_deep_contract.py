"""Check the local evaluation supplement, its examples and Java surface, entirely offline.

Uses only the Python standard library. The example matcher handles the exact OpenAPI
3.0 subset in this document. The server still owns authorization and state transitions.
"""
from datetime import datetime
import json
import math
from pathlib import Path
import re
from uuid import UUID

ROOT = Path(__file__).resolve().parents[1]
SPEC = ROOT / "docs/evaluation-deep.openapi.json"
JAVA = ROOT / "services/evaluation/src/business/java/io/cloudweave/evaluation"
MEDIA = "application/json"
REF = "#/components/schemas/"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def unique(pairs):
    obj = dict(pairs)
    require(len(obj) == len(pairs), "Duplicate JSON key")
    return obj


def source(name):
    candidates = [JAVA / f"{name}.java"] + list((ROOT / "cloudweave-common").glob(
        f"*/src/main/java/io/cloudweave/evaluation/{name}.java"))
    files = [source for source in candidates if source.is_file()]
    if len(files) != 1:
        raise ValueError(f"Expected one owner of {name}.java")
    return files[0].read_text(encoding="utf-8-sig")


def record_fields(name):
    file, record = name.split(".")
    match = re.search(r"\brecord\s+" + record + r"\s*\((.*?)\)\s*(?:implements[^{}]+)?\{",
                      source(file), re.S)
    require(match, f"Missing Java record {name}")
    # Keep the final identifier of each component, including annotated generic types.
    components = re.sub(r"@\S+?\([^)]*\)", "", match[1])
    components = re.sub(r"<[^<>]*>", "", components)
    return {part.split()[-1] for part in components.split(",")}


def examples_match(spec, schema, value):
    """Strict comparison for the request and response examples in this supplement."""
    if "$ref" in schema:
        name = schema["$ref"][len(REF):]
        return examples_match(spec, spec["components"]["schemas"][name], value)
    if "oneOf" in schema:
        return sum(examples_match(spec, s, value) for s in schema["oneOf"]) == 1
    if value is None:
        return schema.get("nullable", False)
    kind = schema["type"]
    if "enum" in schema and value not in schema["enum"]:
        return False
    if kind == "object":
        props = schema.get("properties", {})
        return (isinstance(value, dict)
                and set(schema.get("required", ())) <= value.keys() <= props.keys()
                and all(examples_match(spec, props[k], v) for k, v in value.items()))
    if kind == "array":
        return (isinstance(value, list)
                and schema.get("minItems", 0) <= len(value) <= schema.get("maxItems", math.inf)
                and (not schema.get("uniqueItems") or
                     len({json.dumps(x, sort_keys=True) for x in value}) == len(value))
                and all(examples_match(spec, schema["items"], v) for v in value))
    if kind == "boolean":
        return type(value) is bool
    if kind in ("number", "integer"):
        return (type(value) in (int, float) and math.isfinite(value)
                and (kind == "number" or type(value) is int)
                and schema.get("minimum", -math.inf) <= value <= schema.get("maximum", math.inf)
                and (not schema.get("exclusiveMinimum") or value > schema["minimum"]))
    require(kind == "string", f"Unhandled schema type {kind}")
    if not isinstance(value, str):
        return False
    try:
        if schema.get("format") == "uuid":
            UUID(value)
        if schema.get("format") == "date-time":
            if datetime.fromisoformat(value.replace("Z", "+00:00")).tzinfo is None:
                return False
    except ValueError:
        return False
    return (schema.get("minLength", 0) <= len(value) <= schema.get("maxLength", math.inf)
            and ("pattern" not in schema or re.fullmatch(schema["pattern"], value) is not None))


def verify_references(spec):
    models = spec["components"]["schemas"]
    reached = set()

    def walk(data):
        if isinstance(data, list):
            for item in data:
                walk(item)
        elif isinstance(data, dict):
            if "$ref" in data:
                ref = data["$ref"]
                name = ref[len(REF):]
                require(ref.startswith(REF) and name in models and len(data) == 1, ref)
                if name not in reached:
                    reached.add(name)
                    walk(models[name])
            if "properties" in data:
                require(data.get("additionalProperties") is False, "Unbounded object")
                require(set(data.get("required", ())) <= data["properties"].keys(),
                        "Missing required property")
            for v in data.values():
                walk(v)

    walk(spec["paths"])
    require(models.keys() == reached, f"Unreferenced schemas: {models.keys() - reached}")


def verify_records(models):
    # Tagged unions use the same wire fields with more restrictive role / kind constraints.
    contracts = {
        "BlindReview.Reader": "BlindReader", "BlindReview.Start": "BlindStart",
        "BlindReview.Entry": "BlindEntry", "BlindReview.Ballot": "BlindBallot",
        "BlindReview.Item": "BlindItem",
        "BlindReview.View": "BlindOwnerPending BlindOwnerClosed BlindReaderView",
        "BlindScoring.Policy": "BlindPolicy", "BlindScoring.Mark": "BlindMark",
        "BlindScoring.Result": "BlindResult", "BlindScoring.Report": "BlindReport",
        "ProbeRegistry.Module": "SemanticModule AttributionModule",
        "ProbeService.Request": "SemanticDirectRequest SemanticReplayRequest AttributionRequest",
        "ProbeService.Receipt": "ProbeReceipt", "ProbeService.Recent": "ProbeRecent",
        "ProbeService.Result": "ProbeUnscored SemanticDone AttributionDone",
        "Assessment.Assessment": "SemanticAssessment AttributionAssessment",
        "SemanticEvidence.Anchor": "SemanticAnchor GoldAnchor",
        "SemanticEvidence.Claim": "SemanticClaim", "SemanticEvidence.Summary": "SemanticSummary",
        "AttributionProbe.Input": "AttributionInput", "AttributionProbe.Action": "AttributionAction",
        "AttributionProbe.Analysis": "AttributionAnalysis",
        "AttributionEvidence.Case": "AttributionCase", "AttributionEvidence.Signal": "Signal",
    }
    for record, variants in contracts.items():
        for name in variants.split():
            require(record_fields(record) == models[name]["properties"].keys(), name)
    direct = set(models["SemanticDirect"]["properties"])
    replay = set(models["SemanticReplay"]["properties"])
    require(direct | replay == record_fields("SemanticProbe.Input"), "Semantic input fields")
    keys = re.search(r"\bMETRICS\s*=\s*Set\.of\((.*?)\);", source("EvalInputs"), re.S)
    require(set(re.findall(r'"(\w+)"', keys[1])) == set(models["MetricKey"]["enum"]),
            "Metric registry changed")


def verify_operations(spec):
    api = source("EvaluationApi")
    prefix = spec["servers"][0]["url"]
    require(prefix == "/admin/evaluations" and f'@RequestMapping("{prefix}")' in api, "API prefix")
    routes = re.findall(r'@(Post|Get)Mapping\(\s*(?:value\s*=\s*)?"(/(?:blind|probes)[^"]*)"', api)
    declared = {(method, path) for path, methods in spec["paths"].items() for method in methods}
    require(len(declared) == 9 and declared == {(k.lower(), p) for k, p in routes}, "Route drift")
    require(spec["security"] == [{"bearer": []}]
            and spec["components"]["securitySchemes"]["bearer"] == {"type": "http", "scheme": "bearer"},
            "Bearer authentication")
    names = set()
    examples = 0
    for path, methods in spec["paths"].items():
        for method, op in methods.items():
            require(op["operationId"] not in names and "security" not in op, path)
            names.add(op["operationId"])
            params = {p["name"]: p for p in op.get("parameters", [])}
            if "{id}" in path:
                p = params["id"]
                require(p["in"] == "path" and p["required"] and p["schema"]["format"] == "uuid", path)
            if path == "/probes" and method == "post":
                key = params["Idempotency-Key"]
                require(key["required"] and key["in"] == "header", "Missing idempotency key")
                require(key["schema"]["pattern"].strip("^$") in source("ProbeService"), "Key format")
            expected = method == "post" and not path.endswith("/cancel")
            require(("requestBody" in op) == expected, path)
            empty = path.endswith(("/vote", "/cancel"))
            success = op["responses"]["204" if empty else "200"]
            require(("content" not in success) == empty, path)
            for container in [op.get("requestBody"), success]:
                if not container or "content" not in container:
                    continue
                media = container["content"][MEDIA]
                require(media["examples"], path)
                for label, item in media["examples"].items():
                    require(examples_match(spec, media["schema"], item["value"]), f"{path} {label}")
                    examples += 1
    return len(names), examples

def reject_bad_examples(spec):
    def examples(path, post=False):
        operation = spec["paths"][path]["post" if post else "get"]
        container = operation["requestBody"] if post else operation["responses"]["200"]
        return {k: v["value"] for k, v in container["content"][MEDIA]["examples"].items()}

    start = examples("/blind", True)["synthetic"]
    views = examples("/blind/{id}")
    reader = views["reader"]
    bodies = examples("/probes", True)
    direct, replay, attribution = (bodies[k] for k in ("inline", "replay", "attribution"))
    results = examples("/probes/{id}")
    good = results["semantic"]
    invalid = {
        "BlindStart": [dict(start, consent=False), dict(start, readers=start["readers"] * 2),
                       dict(start, readers=start["readers"][:1] * 3),
                       dict(start, policy={"passAt": 1, "maxGap": 0})],
        "BlindBallot": [{"marks": []}, {"marks": [{"ticket": reader["id"], "score": 0}]}],
        "BlindView": [dict(reader, report=views["owner"]["report"]), dict(reader, source=start["jobId"]),
                      dict(reader, items=[dict(reader["items"][0], caseId="private")])],
        "ProbeRequest": [dict(direct, consent=False), dict(direct, jobs=replay["jobs"]),
                         dict(direct, input=dict(direct["input"], minFaithfulness=0)),
                         dict(direct, input=dict(direct["input"], noiseBelow=2.5)),
                         dict(replay, input=dict(replay["input"], answer="hidden")),
                         dict(attribution, jobs=[]), dict(attribution, input=dict(maxCases=9, minConfidence=.9)),
                         dict(attribution, input=dict(maxCases=4, minConfidence="0.9")),
                         dict(attribution, input=direct["input"]), dict(attribution, kind="unknown")],
        "ProbeResult": [dict(good, advisoryOnly=False), dict(good, status="FAILED"),
                        dict(good, assessment=None), dict(good, kind="ATTRIBUTION"),
                        dict(results["pending"], status="DONE")],
    }
    for name, rows in invalid.items():
        for index, case in enumerate(rows):
            require(not examples_match(spec, spec["components"]["schemas"][name], case),
                    f"{name} accepted bad case {index}")
    return sum(map(len, invalid.values()))


def main():
    spec = json.loads(SPEC.read_text(encoding="utf-8-sig"), object_pairs_hook=unique)
    require(spec["openapi"] == "3.0.3" and spec["info"]["version"], "OpenAPI metadata")
    verify_references(spec)
    models = spec["components"]["schemas"]
    verify_records(models)
    routes, examples = verify_operations(spec)
    rejected = reject_bad_examples(spec)
    print(f"PASS offline: {routes} operations, {len(models)} schemas, "
          f"{examples} examples, {rejected} negative cases")


if __name__ == "__main__":
    main()
