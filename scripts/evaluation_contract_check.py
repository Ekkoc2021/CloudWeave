"""Check the alert and archive projection against the documented response keys, on loopback."""
import json
import os
from pathlib import Path

from evaluation_check import Client, local_environment

ROOT = Path(__file__).resolve().parents[1]
API = json.loads((ROOT/"docs/evaluation-alerts.openapi.json").read_text("utf8"))
SCHEMAS = API["components"]["schemas"]


def validate(schema, value):
    if schema.get("nullable") and value is None:
        return
    if "$ref" in schema:
        return validate(SCHEMAS[schema["$ref"].split("/")[-1]], value)
    if "allOf" in schema:
        for item in schema["allOf"]:
            validate(item, value)
        return
    kind = schema["type"]
    if kind == "object":
        assert isinstance(value, dict)
        keys = set(value)
        assert set(schema.get("required", [])) <= keys <= set(schema["properties"]), sorted(keys)
        for key, item in value.items():
            validate(schema["properties"][key], item)
    elif kind == "array":
        assert isinstance(value, list)
        for item in value:
            validate(schema["items"], item)
    elif kind == "string":
        assert type(value) is str and value in schema.get("enum", [value])
    elif kind == "boolean":
        assert type(value) is bool
    else:
        assert kind in ("integer", "number")
        assert type(value) is int or (kind == "number" and type(value) is float)
        assert schema.get("minimum", value) <= value <= schema.get("maximum", value)


def main():
    port, tokens = local_environment()
    assert len(API["paths"]) == 10
    admin, member, other = [Client(port, token) for token in tokens]
    review = Client(port, os.environ["CW_REVIEW_TOKEN"])
    path = "/studies/archive"
    member.call(path, expect=403)
    for who in (admin, other, review):
        archive = who.call(path)
        validate(SCHEMAS["Archive"], archive)
        assert not archive["enabled"] and not archive["buckets"]
        page = who.call("/alerts")
        validate(SCHEMAS["Page"], page)
        if who is not other:
            record = next(a for a in page["alerts"] if a["state"] == "CLOSED" and a.get("retest"))
            detail = who.call("/alerts/"+record["id"])
            validate(SCHEMAS["Detail"], detail)
            if who is review:
                assert not any(record.get(k) for k in ("job", "failed", "verified", "regression"))
    print("PASS 10 routes, alert and archive projections, anonymous review, retention off")


if __name__ == "__main__":
    main()
