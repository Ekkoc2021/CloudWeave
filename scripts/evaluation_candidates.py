"""Apply the optimizer to the private output of evaluation_trials.py. No additional model calls."""
import json
import sys
from evaluation_check import Client, local_environment
from evaluation_trials import study


def main():
    port, tokens = local_environment()
    admin = Client(port, tokens[0])
    with open(sys.argv[1], encoding="utf-8") as stream:
        ids = json.load(stream)["ids"]
    assert len(ids) == 6
    example = next(r["example"] for r in admin.call("/studies/modules") if r["kind"] == "OPTIMIZATION")
    draft = study(admin, "OPTIMIZATION", dict(example, phase="GENERATE"), [ids[0]])
    assert draft["detail"]["proposals"]
    print("proposed", len(draft["detail"]["proposals"]))
    jobs = [ids[n] for n in (0, 3, 4, 5)]
    result = study(admin, "OPTIMIZATION", example, jobs)
    print(result["metrics"], result["findings"])
    admin.call("/studies", dict(kind="OPTIMIZATION", jobs=[ids[0],ids[3],ids[1],ids[4]],
                                input=example), expect=(400,409))
    print("PASS mixed cohorts rejected")


if __name__ == "__main__":
    main()
