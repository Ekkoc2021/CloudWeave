import copy
import unittest

import isolation


class IsolationTest(unittest.TestCase):
    def setUp(self):
        self.current = isolation.snapshot()

    def test_strict_requires_no_debt(self):
        isolation.check(self.current, self.current, strict=True)

    def test_strict_refuses_each_category_even_after_repinning(self):
        for kind in ("shared", "references", "grants"):
            with self.subTest(kind=kind), self.assertRaisesRegex(ValueError, "independence"):
                changed = copy.deepcopy(self.current)
                if kind == "shared":
                    changed[kind].append("Fake.java")
                elif kind == "references":
                    changed[kind]["Fake.java"] = ["cw_run"]
                else:
                    changed[kind]["iam"]["cw_run"] = "S"
                isolation.check(changed, changed, strict=True)

    def test_evaluation_may_not_restore_event_reads_even_by_repinning(self):
        self.current["grants"]["evaluation"]["cw_event"] = "SI"
        with self.assertRaisesRegex(ValueError, "Evaluation"):
            isolation.check(self.current, self.current)

    def test_wider_cross_owner_access_is_rejected(self):
        changed = copy.deepcopy(self.current)
        changed["grants"]["iam"]["cw_event"] = "S"
        with self.assertRaisesRegex(ValueError, "changed"):
            isolation.check(changed, self.current)

    def test_new_table_reference_in_a_service_is_rejected(self):
        changed = copy.deepcopy(self.current)
        changed["references"]["Fake.java"] = ["cw_run"]
        with self.assertRaisesRegex(ValueError, "changed"):
            isolation.check(changed, self.current)
