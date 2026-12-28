"""Exercise the refusal branches without touching the source archives."""
import unittest
from go_live_report import read, prove_deployment, prove_business, prove_recovery, reconcile


class LaunchEvidenceTest(unittest.TestCase):
    def test_build_drift(self):
        d=read("27-drill")
        d["replicas"]["a"]["jar"]="mismatched"
        with self.assertRaisesRegex(ValueError,"build identity"):
            prove_deployment(d)

    def test_unexpected_tool_effect(self):
        d=read("28-drill")
        d["tickets"]["blockedToolCalls"]=1
        with self.assertRaisesRegex(ValueError,"tool calls"):
            prove_business(d)

    def test_copy_same_size_wrong_content(self):
        d=read("29-drill")
        d["backup"]["restored"]["cw_usage"][1]+=1
        with self.assertRaisesRegex(ValueError,"restore"):
            prove_recovery(d)

    def test_lost_charge(self):
        d=read("30-ledger")
        d["charges"]-=1
        with self.assertRaisesRegex(ValueError,"ledger delta"):
            reconcile(read("29-drill")["backup"]["source"],d,read("30-capacity")["runs"])

    def test_hidden_refusal(self):
        d=read("30-capacity")
        d["runs"][-1]["rows"][0]["outcome"]="429/RATE_LIMITED"
        with self.assertRaisesRegex(ValueError,"acceptance failures"):
            reconcile(read("29-drill")["backup"]["source"],read("30-ledger"),d["runs"])


if __name__=="__main__":
    unittest.main()
