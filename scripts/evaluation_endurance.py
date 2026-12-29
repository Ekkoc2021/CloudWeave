"""54. Endurance on a dedicated, synthetic, internally networked pair. Never reads production input."""
import argparse
import json
import os
from pathlib import Path

from launch_lab import QUOTA, digest, guard, prepare, record, request_body
from capacity_lab import exercise
from saturation_check import run
from smoke import request


def seal(output, minutes, sha256):
    """Add provenance even when the zero-error assertion rejected a completed capture."""
    data = json.loads(output.read_text("utf8"))
    if (data.get("seconds") != minutes*60 or len(data.get("windows", [])) != minutes
            or not data.get("restored") or data.get("jarSha256", sha256) != sha256):
        raise ValueError("Do not seal partial or mismatched captures")
    data.update(synthetic=True, stage=54, jarSha256=sha256,
                zeroErrors=data["outcomes"] == {"ok": data["summary"]["success"]},
                workload="hybrid discovery + constrained ticket tool + cross-replica SSE + readback")
    tmp = output.with_suffix(".metadata")
    with tmp.open("x", encoding="utf8", newline="\n") as stream:
        json.dump(data, stream, separators=(",", ":"))
        stream.write("\n")
    tmp.replace(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["ramp", "endurance"])
    parser.add_argument("aliases", type=Path, help="new local-only lab manifest for ramp, reused for endurance")
    parser.add_argument("output", type=Path)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--minutes", type=int, default=60)
    args = parser.parse_args()
    if not __debug__ or os.getenv("CW_LAB_SERIES") != "54" or args.output.exists():
        raise SystemExit("Use CW_LAB_SERIES=54 and new output files; do not use -O")
    guard()
    before = digest(args.jar)
    if args.mode == "ramp":
        if args.aliases.exists():
            raise SystemExit("Use a fresh pair and a new alias manifest")
        keys = prepare()
        record(args.aliases, dict(keys=keys, jar=before))
        report = exercise(keys, 25)
        report.update(stage=54, profile="ramp25", jarSha256=before)
        record(args.output, report)
    else:
        manifest = json.loads(args.aliases.read_text("utf8"))
        if manifest["jar"] != before or not 1 <= args.minutes <= 120:
            raise SystemExit("Verify the ramp artifact and choose 1-120 minutes")
        key = manifest["keys"]["smart"]
        quota = request(QUOTA)
        assert quota["config"]["concurrent"] == 12
        try:
            run(60 * args.minutes, 12, args.output, expected_revision=quota["revision"],
                workload=lambda: (key, lambda _: request_body(True)))
        except AssertionError:
            if args.output.exists() and digest(args.jar) == before:
                seal(args.output, args.minutes, before)
            raise
        seal(args.output, args.minutes, before)
    assert digest(args.jar) == before


if __name__ == "__main__":
    main()
