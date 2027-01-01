"""Strict, size-bounded projection of structured application spans. No raw log forwarding."""
import json
import os
from pathlib import Path
import re
import threading

DOMAINS = frozenset("iam studio runtime model knowledge tool evaluation".split())
ACTIONS = frozenset("""
iam.audit iam.authenticate iam.bind iam.duty iam.fresh iam.preview iam.resolve iam.unbind
studio.availableVersion studio.batch studio.candidate studio.choose studio.draft studio.epoch studio.find studio.flow studio.guardHead studio.items studio.launch studio.published studio.quota studio.releaseVersion studio.reviewObjects studio.rules studio.save studio.stage studio.validateDelegate studio.version
runtime.active runtime.assess runtime.attempts runtime.cancel runtime.capture runtime.checkText runtime.cited runtime.compact runtime.eligible runtime.evaluate runtime.examResults runtime.executing runtime.flowAccess runtime.guard runtime.inboxAck runtime.inboxPull runtime.learned runtime.learning runtime.memory runtime.overlaps runtime.pending runtime.previewText runtime.probeCount runtime.require runtime.scheduled runtime.searchAcquire runtime.searchRelease runtime.skillCheck runtime.sourcesAccess runtime.submitted runtime.trialStats runtime.validateFlow runtime.validateRelease runtime.windowCheck runtime.workflow
model.abandon model.acquire model.charges model.decide model.differences model.embed model.finish model.generate model.prepare model.projectRate model.ready model.release model.report model.reserve model.resolve model.settle model.statement model.states model.totals model.usageTrace
knowledge.documents knowledge.retrieval knowledge.search knowledge.source knowledge.validateSearch knowledge.verifyRetrieval
tool.approvalBind tool.approvalCheck tool.approvalRollback tool.configure tool.eligible tool.inboxAck tool.inboxPull tool.inspect tool.invoke tool.offers tool.parameters tool.pending tool.ticketDestination tool.ticketRequest tool.unattended tool.validate tool.verify
evaluation.admission evaluation.pinned evaluation.prepare evaluation.verify
""".split())
FIELDS = frozenset("domain kind operation peer traceId spanId parent runId startMs durationUs status".split())
RUN = re.compile(r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")


def _identifier(value, size):
    return len(value) == size and value != "0" * size and re.fullmatch("[a-f0-9]+", value)


def safe(event, routes):
    if not isinstance(event, dict) or event.keys() != FIELDS:
        return False
    for name in FIELDS - {"startMs", "durationUs", "status"}:
        if not isinstance(event[name], str):
            return False
    for name, low, high in (("startMs", 1, 10**14), ("durationUs", 0, 10**14), ("status", 100, 599)):
        if type(event[name]) is not int or not low <= event[name] <= high:
            return False
    if (event["domain"] not in DOMAINS or not _identifier(event["traceId"], 32)
            or not _identifier(event["spanId"], 16)
            or (event["parent"] and not _identifier(event["parent"], 16))
            or (event["runId"] and not RUN.fullmatch(event["runId"]))):
        return False
    op, peer = event["operation"], event["peer"]
    if event["kind"] == "http":
        return peer == "edge" and (op == "unmapped" or op in routes)
    if event["kind"] == "rpc":
        return op in ACTIONS and (peer == "unknown" or peer in DOMAINS)
    return event["kind"] == "worker" and peer == "queue" and op == "run.execute"


def templates(root):
    source = Path(root, "scripts/migration/ownership.tsv").read_text(encoding="utf-8-sig")
    return {line.split("\t", 1)[0] for line in source.splitlines()
            if re.match(r"^(GET|POST|PUT|PATCH|DELETE) /", line)}


class TraceWriter:
    def __init__(self, destination, root, maximum=100_000):
        self.routes = templates(root)
        self.lock = threading.Lock()
        self.maximum = maximum
        self.written = self.dropped = 0
        self.out = open(destination, "x", encoding="utf-8", buffering=1,
                        opener=lambda path, flags: os.open(path, flags, 0o600))

    def receive(self, domain, line):
        _, sep, payload = line.partition(b"cw_span ")
        if not sep:
            return
        try:
            event = json.loads(payload)
            if not safe(event, self.routes) or event["domain"] != domain:
                raise ValueError
        except (ValueError, RecursionError):
            with self.lock:
                self.dropped += 1
            return
        with self.lock:
            if self.out.closed or self.written >= self.maximum:
                self.dropped += 1
                return
            try:
                self.out.write(json.dumps(event, separators=(",", ":")) + "\n")
                self.written += 1
            except OSError:
                # Keep draining process output even if the disk fills.
                self.dropped += 1

    def close(self):
        with self.lock:
            self.out.close()
