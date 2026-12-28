"""Regression tests for false passes in the offline report. Does not modify the archives."""
import json
import unittest

from intelligence_report import ARCHIVE, verify_samples
from phase24_report import arms, incident, sustained, transport


def read(name):
    return json.loads((ARCHIVE/("24-"+name+".json")).read_text("utf8"))


class EvidenceTest(unittest.TestCase):
    def test_partial_window_cannot_pass(self):
        with self.assertRaisesRegex(ValueError, "minute count"):
            verify_samples(read("interrupted")["driver"])

    def test_incident_is_not_a_pass(self):
        record=read("incident")
        with self.assertRaisesRegex(ValueError, "failed requests"):
            verify_samples(record["driver"])
        with self.assertRaisesRegex(ValueError, "not a successful run"):
            sustained(record)

    def test_failed_task_still_must_settle(self):
        record=read("incident")
        record["failures"][0]["charges"][-1]["basis"]="RESERVED"
        with self.assertRaisesRegex(ValueError, "unsettled failure"):
            incident(record)

    def test_cannot_mix_timings_from_different_tasks(self):
        record=read("incident")
        record["internal"][52]["other_us"]+=100000
        with self.assertRaisesRegex(ValueError, "same-task billing split"):
            incident(record)

    def test_false_positive_cannot_be_approved(self):
        record=read("performance")
        record["learning"]["quality"]["unsafe"]["state"]="REVIEW"
        with self.assertRaisesRegex(ValueError, "unsafe pass"):
            arms(record)

    def test_tool_replay_cannot_pass(self):
        record=read("transport")
        record["injection"]["protected"]["tools"].append("current_date")
        with self.assertRaisesRegex(ValueError, "retry and side effects"):
            transport(record,read("incident"),read("saturation"))

    def test_no_speedup_by_disabling_sync(self):
        record=read("transport")
        record["soak"]["cluster"]["settings"]["synchronous_commit"]="off"
        with self.assertRaisesRegex(ValueError, "durability"):
            transport(record,read("incident"),read("saturation"))


if __name__=="__main__":
    unittest.main()
