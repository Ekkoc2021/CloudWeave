package io.cloudweave.tool;

import io.cloudweave.common.*;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.*;

/** Destinations and ACL object identity are defined by operators, never by imported files. */
@ConfigurationProperties("cw.enterprise")
public record EnterpriseSettings(
        List<Operation> http, List<Resource> resources, List<Joint> joints) {
    public record Joint(String project, String tool, Map<String, String> paths) {
        public Joint {
            Json.key(project);
            Json.key(tool);
            paths = Map.copyOf(paths);
            if (paths.isEmpty() || paths.size() > 8) throw Fault.invalid("每个工具允许 1–8 个联合授权维度");
            paths.forEach(
                    (k, v) -> {
                        if (!k.matches("[a-z][a-z0-9_]{0,31}")
                                || !v.matches("(/[A-Za-z][A-Za-z0-9_]{0,47}|/[*]){1,6}"))
                            throw Fault.invalid("联合授权维度或路径无效");
                    });
        }
    }

    public Map<String, String> joint(String project, String alias) {
        return joints.stream()
                .filter(j -> j.project().equals(project) && j.tool().equals(alias))
                .findFirst()
                .map(Joint::paths)
                .orElse(Map.of());
    }

    public record Resource(String project, String server, String remote, String field) {}

    /** ISOLATED is a compatibility option for legacy peers with ambiguous close semantics. */
    public enum ConnectionMode {
        SHARED,
        ISOLATED
    }

    public record Operation(
            String project,
            String server,
            String remote,
            String method,
            String origin,
            String path,
            String field,
            Set<String> fields,
            boolean readOnly,
            String bearer,
            int timeoutMs,
            ConnectionMode connectionMode) {
        public Operation {
            if (connectionMode == null) connectionMode = ConnectionMode.SHARED;
            Json.key(project);
            var uri = ReadOnlyMcp.endpoint(origin);
            if (!uri.getRawPath().isEmpty()
                    || !server.matches("[a-z][a-z0-9]{0,19}")
                    || !remote.matches("[a-z][a-z0-9_-]{0,42}")
                    || !readOnly
                    || !Set.of("GET", "POST").contains(method)
                    || timeoutMs < 100
                    || timeoutMs > 10000) throw Fault.invalid("HTTP 工具仅接受明确批准的只读操作和固定服务源");
            fields = Set.copyOf(fields);
            if (!fields.contains(field)
                    || fields.size() > 32
                    || fields.stream().anyMatch(k -> !k.matches("[A-Za-z][A-Za-z0-9_]{0,47}")))
                throw Fault.invalid("HTTP 对象标识或允许参数有误");
            String actual = path.replace("{" + field + "}", "id");
            if (!actual.matches("/[A-Za-z0-9_./-]{1,240}")
                    || actual.contains("//")
                    || actual.contains("..")
                    || method.equals("POST") && !path.equals(actual))
                throw Fault.invalid("HTTP 路径无效，仅 GET 支持对象路径变量");
        }

        String alias() {
            return server + "_" + remote;
        }

        String address() {
            return origin + path;
        }

        @Override
        public String toString() {
            return project + "/" + alias();
        }
    }

    public EnterpriseSettings {
        joints = joints == null ? List.of() : List.copyOf(joints);
        http = http == null ? List.of() : List.copyOf(http);
        resources = resources == null ? List.of() : List.copyOf(resources);
        var seen = new HashSet<String>();
        for (var op : http)
            if (!seen.add(op.project() + "/" + op.alias()) || McpDirectory.reserved(op.alias()))
                throw Fault.invalid("HTTP 工具重名");
        for (var r : resources)
            if (!seen.add(r.project() + "/" + r.server() + "_" + r.remote())
                    || !r.field().matches("[A-Za-z][A-Za-z0-9_]{0,47}"))
                throw Fault.invalid("工具授权对象配置无效或重名");
        for (var j : joints)
            if (!seen.remove(j.project() + "/" + j.tool()))
                throw Fault.invalid("联合授权须匹配已部署的操作且不可重复");
    }

    Optional<Operation> find(String project, String server, String remote) {
        return http.stream()
                .filter(
                        o ->
                                o.project().equals(project)
                                        && o.server().equals(server)
                                        && o.remote().equals(remote))
                .findFirst();
    }

    Optional<String> objectField(String project, String server, String remote) {
        return resources.stream()
                .filter(
                        o ->
                                o.project().equals(project)
                                        && o.server().equals(server)
                                        && o.remote().equals(remote))
                .map(Resource::field)
                .findFirst();
    }
}
