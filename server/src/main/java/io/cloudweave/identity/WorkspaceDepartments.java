package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.WorkspaceDirectory.Department;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** A global directory for organizing staff. Department membership never implies project access. */
final class WorkspaceDepartments {
    private final JdbcTemplate db;

    WorkspaceDepartments(JdbcTemplate db) {
        this.db = db;
    }

    boolean has(String key) {
        return key != null
                && Boolean.TRUE.equals(
                        db.queryForObject(
                                "select exists(select 1 from cw_department where department=?)",
                                Boolean.class,
                                key));
    }

    void save(Department d) {
        var key = Json.key(d.key());
        var parent = d.parent() == null || d.parent().isBlank() ? null : Json.key(d.parent());
        var name = segment(d.name());
        lockTree();
        if (parent != null && (!has(parent) || wouldCycle(key, parent)))
            throw Fault.invalid("上级部门不存在或会使组织树成环");
        try {
            WorkspaceDirectory.changed(
                    d.version() == 0
                            ? db.update(
                                    "insert into cw_department(department,name,parent) values"
                                            + " (?,?,?)",
                                    key,
                                    name,
                                    parent)
                            : db.update(
                                    """
                                    update cw_department set name=?,parent=?,version=version+1
                                    where department=? and version=?
                                    """,
                                    name,
                                    parent,
                                    key,
                                    d.version()));
        } catch (DataIntegrityViolationException ex) {
            throw Fault.conflict("部门标识已使用，或同一上级下已有同名部门");
        }
    }

    private boolean wouldCycle(String key, String proposedParent) {
        return key.equals(proposedParent)
                || Boolean.TRUE.equals(
                        db.queryForObject(
                                """
                                with recursive ancestors as (
                                    select department,parent from cw_department where department=?
                                    union
                                    select d.department,d.parent from cw_department d
                                        join ancestors a on d.department=a.parent
                                )
                                select exists(select 1 from ancestors where department=?)
                                """,
                                Boolean.class,
                                proposedParent,
                                key));
    }

    String importPath(String path) {
        var parts = segments(path);
        if (parts.isEmpty()) return null;
        lockTree();
        String parent = null;
        for (var part : parts) {
            var existing =
                    db.queryForList(
                            """
                            select department from cw_department
                            where coalesce(parent,'')=coalesce(?,'') and name=?
                            """,
                            String.class,
                            parent,
                            part);
            if (!existing.isEmpty()) {
                parent = existing.get(0);
            } else {
                String id = "dept-" + UUID.randomUUID();
                db.update(
                        "insert into cw_department(department,name,parent) values (?,?,?)",
                        id,
                        part,
                        parent);
                parent = id;
            }
        }
        return parent;
    }

    static List<String> segments(String path) {
        if (path == null || path.isBlank()) return List.of();
        if (path.length() > 3232) throw Fault.invalid("组织路径过长");
        var parts = path.split("/", -1);
        if (parts.length > 32) throw Fault.invalid("组织路径不能超过 32 层");
        return Arrays.stream(parts).map(WorkspaceDepartments::segment).toList();
    }

    private static String segment(String name) {
        var value = WorkspaceDirectory.label(name);
        if (value.contains("/") || value.equals(".") || value.equals(".."))
            throw Fault.invalid("部门名称不能使用斜杠或路径占位符");
        return value;
    }

    private void lockTree() {
        // Two concurrent moves could each pass a standalone cycle check. Only directory edits
        // take this transaction-scoped advisory lock. Authentication and ordinary reads do not.
        db.execute("select pg_advisory_xact_lock(36151, 1)");
    }
}
