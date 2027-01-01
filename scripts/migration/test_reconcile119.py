"""The offline learning page and the dated audit files must report the same items."""
import csv
import json
import unittest

from reconcile119 import NEW, ROOT


class EvidenceTest(unittest.TestCase):
    def test_offline_ledger_matches_all_dispositions(self):
        page = (ROOT / "docs/architecture/119-independence.html").read_text(encoding="utf8")
        start = "const ledgerData = "
        self.assertEqual(1, page.count(start))
        data, _ = json.JSONDecoder().raw_decode(page.split(start, 1)[1])
        counts = {"shared": 156, "grants": 167, "sql": 11}
        self.assertEqual(set(counts), set(data))
        for name, count in counts.items():
            with self.subTest(source=name):
                with (NEW / (name + ".tsv")).open(encoding="utf8", newline="") as stream:
                    rows = list(csv.reader(stream, delimiter="\t"))[1:]
                self.assertEqual(count, len(rows))
                self.assertEqual(rows, data[name])
        self.assertEqual(10, len({r[0] for r in data["sql"]}))
