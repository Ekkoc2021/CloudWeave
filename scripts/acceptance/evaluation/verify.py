"""Run the disposable local CloudWeave evaluation acceptance pack, no load tests.

Use CW_SOAK=isolated and CW_TEST_URL=http://127.0.0.1:<port>. Start scripts/model_fixture.py
and configure "lab" and "lab-vector" to point to that loopback double. Enable probes, plans,
alerts, live and the evaluation worker. Set plans-min-seconds=1 and plans-tick-ms=1000.
Keep archive disabled. Requires six isolated users, CW_CHROME and Node Playwright.

python -B scripts/acceptance/evaluation/verify.py --out <new-directory>
Only stores route templates, status counts and scenario results. Browser and CLI subprocesses
are judged by their assertions and exit codes; their requests do not contribute to route counts.
"""
import argparse
from collections import Counter, defaultdict
import http.client
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Lock

HERE = Path(__file__).resolve().parent
SCRIPTS = HERE.parents[1]
JAVA = SCRIPTS.parent / "services/evaluation/src/business/java/io/cloudweave/evaluation"
sys.path.insert(0, str(SCRIPTS))
from evaluation_check import local_environment

SCENARIOS = {
    'check': ('evaluation_check.py',),
    'external': ('evaluation_external_test.py', 'Case.test_integration'),
    'extended': ('evaluation_extended.py',),
    'blind': ('evaluation_blind.py',),
    'alerts': ('evaluation_alerts.py',),
    'contract': ('evaluation_contract_check.py',),
    'otlp': ('evaluation_otlp.py',),
    'quality': ('evaluation_quality_check.py',),
    'gate': ('quality_gate_check.py',),
    'live': ('evaluation_live.py',),
    'rubric': ('evaluation_rubric.py',),
    'probe': ('evaluation_probe.py',),
    'plans': ('evaluation_plans.py',),
    'admit': ('evaluation_admission_check.py',),
    'memory': ('evaluation_memory_lifecycle.py', 'memory.json'),
    'opt': ('evaluation_optimize.py', '--fixture', 'opt.json'),
    'select': ('evaluation_optimize.py', '--analyse', 'opt.json', 'selection.json'),
    'extra': ('acceptance/evaluation/studies.py',),
    'ui': ('evaluation_ui.cjs', '--live-local'),
    'liveui': ('acceptance/evaluation/live.cjs',),
    'bui': ('evaluation_blind_ui.cjs',),
    'aui': ('evaluation_alerts_ui.cjs',),
    'pui': ('evaluation_probe_ui.cjs', '--fixture'),
}
UUID = re.compile(r'\b[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}\b')


def declared_routes():
    # Deliberately limited to these controllers' literal Spring mapping annotations.
    routes = set()
    for name in ('EvaluationApi', 'EvaluationAlertsApi', 'RegressionApi', 'StudyArchive'):
        code = (JAVA / (name + '.java')).read_text(encoding='utf-8')
        base = re.search(r'@RequestMapping\("([^"]+)"', code)
        mappings = re.findall(r'@(Get|Put|Post)Mapping(?:\((?:value\s*=\s*)?"([^"]+)")?', code)
        for method, suffix in mappings:
            routes.add(method.upper() + ' ' + (base[1] if base else '') + suffix)
    if len(routes) != 39:
        raise SystemExit('Controller mappings changed. Reconcile route inventory first.')
    return routes


def observe(port, routes, counters):
    # Executed in a single disposable child before importing any case helpers.
    # Never record request headers, body, query string, URL identifiers or response data.
    lock = Lock()

    class ObservedConnection(http.client.HTTPConnection):
        def request(self, method, url, *args, **kwargs):
            if self.host != '127.0.0.1':
                raise ValueError('Only loopback fixtures are permitted')
            path = UUID.sub('{id}', url.partition('?')[0])
            path = re.sub(r'^/admin/agents/[^/]+/regression\b', '/admin/agents/{key}/regression', path)
            self.operation = method + ' ' + path
            return super().request(method, url, *args, **kwargs)

        def getresponse(self):
            response = super().getresponse()
            if self.port == port and self.operation in routes:
                with lock:
                    counters[self.operation][str(response.status)] += 1
            return response

    # local_environment was imported early, so its module retains the original direct alias.
    import evaluation_check
    evaluation_check.HTTPConnection = http.client.HTTPConnection = ObservedConnection


def preflight(tokens):
    from smoke import request
    project = request('/v1/me', token=tokens[0])
    member = request('/v1/me', token=tokens[1])
    other = request('/v1/me', token=tokens[2])
    assert project['role'] == other['role'] == 'OWNER' and member['role'] == 'VIEWER'
    assert project['project'] == member['project'] != other['project']
    for var, user, client in [('CW_REVIEW_TOKEN', 'inspector', 'audit'),
                              ('CW_RATER_TOKEN', 'tester', 'qa'),
                              ('CW_ARBITER_TOKEN', 'arbiter', 'panel')]:
        peer = request('/v1/me', token=os.environ[var])
        assert peer['project'] == project['project'] and peer['role'] == 'OWNER'
        assert peer['user'] == user and peer['client'] == client
    models = {p['alias']: p['allowedModels'] for p in request('/admin/models/providers') if p['configured']}
    assert {'ok', 'no-tool', 'latency'} <= set(models['lab'])
    assert 'index-only' in models['lab-vector']
    plans = request('/admin/evaluations/plans')
    assert plans['enabled'] and plans['minimum'] == 1
    assert len(request('/admin/evaluations/probes/modules')) == 2


def child(name, port):
    target, *args = SCENARIOS[name]
    if not target.endswith('.py'):
        raise SystemExit('Use Node for browser scenarios')
    counts = defaultdict(Counter)
    observe(port, declared_routes(), counts)
    sys.argv = [str(SCRIPTS / target), *args]
    try:
        runpy.run_path(sys.argv[0], run_name='__main__')
    finally:
        with Path(name + '.http.json').open('x', encoding='utf8') as fp:
            json.dump(counts, fp)


def run(output):
    routes = declared_routes()
    counts = defaultdict(Counter)
    checks = {}
    output.mkdir(parents=True, exist_ok=False)
    with TemporaryDirectory(dir=output) as work:
        for name, (script, *args) in SCENARIOS.items():
            ui = script.endswith('.cjs')
            command = (['node', str(SCRIPTS / script), *args] if ui else
                       [sys.executable, '-B', str(Path(__file__).resolve()), '--child', name])
            try:
                proc = subprocess.run(command, cwd=work, capture_output=True, timeout=240)
                passed = proc.returncode == 0
                if ui:
                    passed = passed and any(line.startswith(b"PASS ") for line in proc.stdout.splitlines())
            except subprocess.TimeoutExpired:
                passed = False
            if not ui:
                file = Path(work) / (name + '.http.json')
                passed = passed and file.is_file()
                if file.is_file():
                    for path, statuses in json.loads(file.read_text(encoding='utf8')).items():
                        counts[path].update(statuses)
            print('PASS' if passed else 'FAIL', name, flush=True)
            checks[name] = passed
    missing = sorted(r for r in routes if not any(s.startswith('2') for s in counts[r]))
    total = sum(counts.values(), Counter())
    ok = all(checks.values()) and not missing and not any(s.startswith('5') for s in total)
    summary = dict(passed=ok, checks=checks, routes=counts, statuses=total, missing=missing)
    (output / 'summary.json').write_text(json.dumps(summary, indent=2, sort_keys=True), encoding='utf8')
    print('Evaluation routes with a 2xx:', len(routes)-len(missing), 'of', len(routes))
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--out', type=Path)
    group.add_argument('--child', choices=SCENARIOS, help=argparse.SUPPRESS)
    args = parser.parse_args()
    port, tokens = local_environment()
    os.environ.update(NO_PROXY='127.0.0.1,localhost', CW_EXTERNAL_INTEGRATION='1',
                      CW_EXTERNAL_BENCH='0', PYTHONIOENCODING='utf-8')
    if args.child:
        return child(args.child, port)
    try:
        preflight(tokens)
    except Exception as error:
        raise SystemExit('Check the isolated identities, model fixture and flags: ' + type(error).__name__) from None
    return run(args.out)


if __name__ == '__main__':
    sys.exit(main())
