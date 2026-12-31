import copy
import unittest

import isolation


class IsolationTest(unittest.TestCase):
    def setUp(self):
        self.current = isolation.snapshot()

    def test_strict_detects_existing_debt(self):
        with self.assertRaisesRegex(ValueError, "independence"):
            isolation.check(self.current, self.current, strict=True)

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
