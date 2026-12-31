"""Offline client-side checks for reviewed business rules and security boundaries."""
import unittest

from jsonschema import Draft202012Validator, FormatChecker

from management_contract import OUTPUT, USERS, read, ref


class ManagementContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = read(OUTPUT)
        cls.root = Draft202012Validator(cls.doc, format_checker=FormatChecker())

    def exercise(self, model, good, *bad):
        validator = self.root.evolve(schema=ref(model))
        validator.validate(good)
        for index, obj in enumerate(bad):
            with self.subTest(case=index):
                self.assertFalse(validator.is_valid(obj))

    def test_controller_namespaces(self):
        paths = self.doc["paths"]
        self.assertNotIn("/identity/v1/console/logout", paths)
        self.assertEqual(paths["/v1/console/logout"]["post"]["security"], [{"Project": []}])
        self.assertEqual(paths["/identity/logout"]["post"]["security"], [{"Console": []}])
        self.assertEqual(paths[USERS]["post"]["security"], [{"Directory": []}])
        self.assertEqual(paths["/learn/status"]["get"]["security"], [])

    def test_documents(self):
        base = "/admin/knowledge-bases/{kb}/documents/{key}"
        item = self.doc["paths"][base]
        self.assertEqual(set(item), {"delete", "put"})
        for op in item.values():
            self.assertEqual([p["name"] for p in op["parameters"] if p["in"] == "path"], ["kb", "key"])
        self.assertNotIn("content", item["delete"]["responses"]["204"])
        ingest = self.doc["paths"][base + "/jobs"]["post"]
        self.assertIn("202", ingest["responses"])
        form = ingest["requestBody"]["content"]["multipart/form-data"]["schema"]
        self.assertIn("file", form["required"])
        self.assertEqual(form["properties"]["file"]["format"], "binary")

    def test_directory_can_only_disable(self):
        patch = {"schemas": ["urn:ietf:params:scim:api:messages:2.0:PatchOp"]}
        op = {"op": "replace", "value": False, "path": "active"}
        self.exercise("DisableUser", dict(patch, Operations=[op]),
                      dict(patch, Operations=[dict(op, value=True)]), dict(patch, Operations=[op, op]),
                      dict(patch, Operations=[dict(op, path="userName")]))

    def test_mcp(self):
        valid = {"status": "APPROVED", "reason": "已核对范围"}
        self.exercise("In_McpContracts_Decision", valid, dict(valid, status="PENDING"), dict(valid, reason=" "))
        proposal = dict(server="orders", remote="detail", purpose="query", exclusion="write",
                        example="lookup", maxChars=512, reconnect=False)
        self.exercise("In_McpContracts_Proposal", proposal, dict(proposal, server="!orders"))

    def test_identity(self):
        valid = dict(role="ADMIN", channel="KEY", enabled=True, delegable=False, maxInFlight=2,
                     rights={"agents": [], "documents": [], "objects": []})
        self.exercise("In_MemberProfile", valid, dict(valid, role="OWNER"), dict(valid, channel="CONSOLE"),
                      dict(valid, channel="ENTERPRISE"), dict(valid, delegable=True), dict(valid, subject="staff"))

    def test_schedule(self):
        valid = dict(cron="0 0 8 * * *", ref="job@1", enabled=True, input={"message": "检查"})
        self.exercise("In_FlowSchedules_Change", valid, dict(valid, cron="1 0 8 * * *"),
                      dict(valid, input={"message": "检查", "conversationId": "418f53d0-3a0d-49ad-aebb-daab18cbcf70"}))

    def test_deployment_gate(self):
        enabled = dict(expectedRevision=0, enabled=True)
        self.exercise("In_RegressionApi_Bind", dict(enabled, suiteId="418f53d0-3a0d-49ad-aebb-daab18cbcf70"),
                      enabled, dict(enabled, maxAgeMinutes=4))

    def test_model(self):
        valid = dict(name="线路", model="chat", kind="CHAT", provider="demo", maxTokens=512)
        self.exercise("In_ModelProfile", valid, dict(valid, kind="EMBEDDING"), dict(valid, thinking=True),
                      {k: v for k, v in valid.items() if k != "maxTokens"})

    def test_application(self):
        valid = dict(name="线路", mode="CHAT", instructions="解释工单", description="", topK=1, timeoutSeconds=5)
        self.exercise("In_AgentSpec", valid, dict(valid, topK=0), dict(valid, instructions=" "),
                      dict(valid, tools=[" "]), dict(valid, role="OWNER"))


if __name__ == "__main__":
    unittest.main()
