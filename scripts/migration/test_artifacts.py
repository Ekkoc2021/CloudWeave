"""Exercise the deployed class scanner without Maven, a JVM or a database."""
from io import BytesIO
import struct
import unittest
from zipfile import ZipFile

import artifacts


def class_file(*values):
    # Include a two-slot long and a normal class reference before the SQL constants.
    def utf8(text):
        data = text.encode()
        return struct.pack(">BH", 1, len(data)) + data

    header = struct.pack(">IHHH", 0xCAFEBABE, 0, 65, 7 + len(values))
    pool = (utf8("io/cloudweave/Probe") + struct.pack(">BH", 7, 1)
            + utf8("java/lang/Object") + struct.pack(">BH", 7, 3)
            + struct.pack(">BQ", 5, 42) + b"".join(map(utf8, values)))
    return header + pool + struct.pack(">7H", 0x21, 2, 4, 0, 0, 0, 0)


def archive(path, content):
    result = BytesIO()
    with ZipFile(result, "w") as jar:
        jar.writestr(path, content)
    return result.getvalue()


class ArtifactTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.owners = artifacts.table_owners()

    def scan(self, content, domain="model", seen=None):
        with ZipFile(BytesIO(content)) as jar:
            artifacts.inspect_jar(jar, domain, seen or {}, self.owners)

    def test_nested_recovery_sql_rejected_even_when_the_bean_is_disabled(self):
        entry = "io/cloudweave/reservation/ReservationRecovery.class"
        code = class_file("cw.reservation.role", "runtime",
                          "select exists(select from cw_run where id=? and project=?)")
        boot = archive("BOOT-INF/lib/reservation.jar", archive(entry, code))
        self.scan(boot, "runtime")
        with self.assertRaisesRegex(ValueError, r"model .*reservation.jar!.*Recovery.class.*cw_run owned by runtime"):
            self.scan(boot)

    def test_direct_foreign_reads_and_writes(self):
        for sql in (
            'SELECT * FROM "runtime"."cw_run"',
            "select * from cw_usage u join /* comment */ cw_run r on r.id=u.run_id",
            "select * from cw_usage u, cw_run r",
            "INSERT INTO runtime.cw_run(id) VALUES (?)",
            "UPDATE ONLY cw_run SET status=?",
            "delete from -- note\n cw_run where id=?",
            "with x as (delete from cw_run returning id) select * from x",
            "merge into cw_run using cw_usage on false",
            "truncate table cw_run",
            "copy cw_run to stdout",
        ):
            with self.subTest(sql=sql), self.assertRaisesRegex(ValueError, "foreign SQL.*cw_run"):
                self.scan(archive("BOOT-INF/classes/io/cloudweave/Probe.class", class_file(sql)))

    def test_inner_class_in_a_nested_multi_release_dependency(self):
        lib = archive("META-INF/versions/21/io/cloudweave/Probe$Nested.class",
                      class_file("select 1 from CW_EVENT"))
        with self.assertRaisesRegex(ValueError, r"a.jar!lib/b.jar!.*Nested.class.*cw_event"):
            self.scan(archive("BOOT-INF/lib/a.jar", archive("lib/b.jar", lib)))

    def test_metadata_lookups_local_queries_and_unrelated_constants_are_allowed(self):
        self.scan(archive("BOOT-INF/classes/io/cloudweave/Probe.class", class_file(
            "select has_table_privilege('online.cw_library_charge','INSERT') from pg_roles",
            "select has_any_column_privilege('runtime.cw_run', 'SELECT,UPDATE')",
            "update cw_usage set project=? /* from cw_run */",
            "select * from cw_domain_outbox", "metric name", "cw_run")))

    def test_still_rejects_foreign_owned_class_without_sql(self):
        path = "BOOT-INF/classes/io/cloudweave/Probe.class"
        with self.assertRaisesRegex(ValueError, "foreign class"):
            self.scan(archive(path, class_file()), seen={path: "runtime"})

    def test_support_projections_and_local_schema_qualification(self):
        for table, owner in artifacts.SUPPORT.items():
            other = "tool" if owner != "tool" else "runtime"
            binary = archive("io/cloudweave/Probe.class", class_file(f"select id from {table}"))
            self.scan(binary, owner)
            with self.subTest(table=table), self.assertRaisesRegex(ValueError, table):
                self.scan(binary, other)
        for statement in ('select * from "tool"."cw_domain_outbox"',
                          'delete from tool /* */ .cw_audit_outbox',
                          'select * from cw_work_index', 'select * from cw_reservation_history'):
            with self.subTest(statement=statement), self.assertRaises(ValueError):
                self.scan(archive("io/cloudweave/Probe.class", class_file(statement)), "iam")

    def test_activation_marker_is_read_only(self):
        self.scan(archive("io/cloudweave/Probe.class", class_file("select active from online.cw_online_owner")))
        for sql in ('update online.cw_online_owner set active=true', 'delete from "online"."cw_online_owner"',
                    'truncate only cw_online_owner', 'insert into cw_online_owner values (?)'):
            with self.subTest(sql=sql), self.assertRaisesRegex(ValueError, "read-only"):
                self.scan(archive("io/cloudweave/Probe.class", class_file(sql)))

    def test_unreadable_class_fails_closed(self):
        with self.assertRaisesRegex(ValueError, "Invalid class"):
            self.scan(archive("io/cloudweave/Probe.class", b"invalid"))
