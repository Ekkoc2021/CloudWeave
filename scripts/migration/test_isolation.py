import copy
import unittest

import isolation


class IsolationTest(unittest.TestCase):
    def setUp(self):
        self.current = isolation.snapshot()

    def test_strict_requires_no_debt(self):
        isolation.check(self.current, self.current, strict=True)

    def test_no_disguised_components_or_data_access_in_contracts(self):
        for source in ("  @Service class Writes {}", "@org.springframework.stereotype.Repository",
                       "@Mapper interface Runs {}", "@Transactional public void send() {}",
                       "private javax.sql.DataSource connection;", "import org.springframework.jdbc.core.JdbcTemplate;",
                       "import org.apache.ibatis.annotations.Select;", "@DubboService class Impl {}"):
            with self.subTest(source=source):
                self.assertTrue(isolation.shared_implementation(source, contract=True))
        self.assertFalse(isolation.shared_implementation("public record Limit(long tokens) {}", contract=True))

    def test_strict_rejects_reintroduced_policy_methods_without_spring_annotations(self):
        for file, method in (("GuardPolicy.java", "signal"), ("FlowDefinition.java", "authorize"),
                             ("Actor.java", "canReview"), ("ReservationStore.java", "recoveryBatch")):
            with self.subTest(file=file):
                self.assertTrue(isolation.misplaced_decision(file, "public void " + method + " () {}"))
        self.assertFalse(isolation.misplaced_decision("ToolReviewer.java", "boolean canReview()"))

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
