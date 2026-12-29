"""Mutations of the shipped synthetic control must fail, even if its top-line numbers look good."""
import gzip
import json
import unittest

import billing_evidence as evidence


class BillingCheck(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = json.loads(gzip.decompress(evidence.RAW.read_bytes()))[0]

    def setUp(self):
        self.entry = json.loads(json.dumps(self.source))
        self.db = self.entry["database"]
        self.capture = self.entry["capture"]

    def check(self):
        audit = self.source["capture"]["audit"]
        return evidence.audit(self.entry,self.source["database"]["jar"],audit["image"],"A",1,True)

    def test_valid(self):
        self.assertEqual(len(self.check()["pulses"]),3)

    def test_missing_peak(self):
        self.db["total"]["paired"] -= 1
        self.assertRaises(AssertionError,self.check)

    def test_impossible_phase(self):
        self.db["samples"][0]["db_us"] = self.db["samples"][0]["lock_us"]-1
        self.assertRaises(AssertionError,self.check)

    def test_no_pulse(self):
        self.entry["watch"] = [s for s in self.entry["watch"] if "|pulse|" not in s]
        self.assertRaises(AssertionError,self.check)

    def test_control_as_real(self):
        self.db["pulse"] = False
        self.assertRaises(AssertionError,self.check)

    def test_duplicate(self):
        self.capture["audit"]["downstream"]["duplicate"] = 1
        self.assertRaises(AssertionError,self.check)

    def test_clock_reversal(self):
        self.entry["watch"].reverse()
        self.assertRaises(AssertionError,self.check)

    def test_changed_histogram(self):
        self.capture["windows"][0]["histogram"]["123"] = 99
        self.assertRaises(AssertionError,self.check)


if __name__ == "__main__":
    unittest.main()
