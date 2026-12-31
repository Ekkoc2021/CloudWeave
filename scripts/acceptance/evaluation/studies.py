"""Synthetic studies against an isolated HTTP evaluation service; no paid providers."""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from evaluation_check import Client, local_environment
from evaluation_live import make_suite, submit, wait
from resilience_check import app, model


def main():
    port, tokens = local_environment()
    owner, viewer, other = [Client(port, t) for t in tokens]
    viewer.call('/studies/modules', expect=403)
    viewer.call('/studies', {}, expect=403)
    owner.call('/studies', dict(kind='UNKNOWN', input={}), expect=400)
    menu = {m["kind"]: m["example"] for m in owner.call('/studies/modules')}
    history = set()

    def assess(kind, jobs=(), data=None):
        payload = dict(kind=kind, input=data or menu[kind], jobs=list(jobs))
        result = owner.call('/studies', payload)
        assert result["advisoryOnly"] and type(result["assessment"]["passed"]) is bool
        history.add(result["id"])
        return result["assessment"]

    # Ten modules accept their bundled study example. SELECTION is exercised separately
    # by evaluation_optimize.py --fixture and --analyse with fresh LIVE batches.
    examples = {"DIALOGUE", "FACTS", "FLOW", "JUDGE_CALIBRATION", "MEDIA", "MEMORY_LIFECYCLE",
                "MUTATIONS", "QUALITY_CONTROL", "TELEMETRY", "TERMINAL"}
    assert set(menu) == examples | {"SELECTION", "RELIABILITY", "OPTIMIZATION"}
    for kind in sorted(examples):
        assert assess(kind)["passed"] == (kind != "FACTS"), kind
    assert history <= {m["id"] for m in owner.call('/studies')}
    assert not (history & {m["id"] for m in other.call('/studies')})
    assert isinstance(owner.call('/blind'), (dict, list))

    # Reject reused IDs and cross-project access. Each valid trial calls the same pinned agent.
    agent = app('eval-sample', model('ok'), None)
    questions = [dict(id='q'+str(i), message='合成工单 '+str(i)+' 的状态码',
                      expected=['OK'], forbidden=['已完工']) for i in range(4)]
    suite = make_suite(owner, questions)
    jobs = [wait(owner, submit(owner, suite, agent))["job"]["id"] for _ in range(3)]
    assert assess('RELIABILITY', jobs)['passed']
    request = dict(kind='RELIABILITY', input=menu['RELIABILITY'], jobs=jobs)
    owner.call('/studies', dict(request, jobs=jobs[:1]*3), expect=400)
    other.call('/studies', request, expect=404)
    output = assess('OPTIMIZATION', [jobs[0]], dict(menu['OPTIMIZATION'], phase='GENERATE'))
    assert output['detail']['proposals']
    print('PASS 10 bundled studies, isolated history, three independent trials and draft generation')


if __name__ == '__main__':
    main()
