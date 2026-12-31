package io.cloudweave.identity;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.Fault;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Deliberately small SCIM 2.0 Users profile. No local account adoption or group-to-admin mapping.
 */
@RestController
@RequestMapping(
        value = ScimSecurity.ROOT + "/Users",
        produces = {"application/scim+json", "application/json"})
final class ScimApi {
    static final String USER = "urn:ietf:params:scim:schemas:core:2.0:User";
    static final String PATCH = "urn:ietf:params:scim:api:messages:2.0:PatchOp";
    private static final String BASE = ScimSecurity.ROOT + "/Users/";
    private static final String SELECT =
            "select scim_id,scim_external,username,display_name,enabled from cw_account where"
                + " scim_issuer=?";
    private static final Pattern FILTER =
            Pattern.compile("(?i)(userName|externalId)\\s+eq\\s+\"([^\"\\\\]{1,255})\"");

    record Resource(
            List<String> schemas,
            UUID id,
            String externalId,
            String userName,
            String displayName,
            boolean active,
            Map<String, String> meta) {}

    record Page(
            List<String> schemas,
            int totalResults,
            int startIndex,
            int itemsPerPage,
            @com.fasterxml.jackson.annotation.JsonProperty("Resources") List<Resource> items) {}

    private final ScimSecurity security;
    private final JdbcTemplate db;
    private final LoginActions actions;
    private final LoginEvents events;
    private final LoginAccounts accounts;
    private final Offboarding offboarding;

    ScimApi(
            ScimSecurity security,
            JdbcTemplate db,
            LoginActions actions,
            LoginEvents events,
            LoginAccounts accounts,
            Offboarding offboarding) {
        this.security = security;
        this.db = db;
        this.actions = actions;
        this.events = events;
        this.accounts = accounts;
        this.offboarding = offboarding;
    }

    private String issuer() {
        if (security.issuer == null || !accounts.installed()) throw Fault.forbidden();
        return security.issuer.toString();
    }

    private List<Resource> rows(String clause, List<Object> args) {
        return db.query(
                SELECT + clause,
                (r, n) -> {
                    UUID id = r.getObject(1, UUID.class);
                    return new Resource(
                            List.of(USER),
                            id,
                            r.getString(2),
                            r.getString(3),
                            r.getString(4),
                            r.getBoolean(5),
                            Map.of("resourceType", "User", "location", BASE + id));
                },
                args.toArray());
    }

    @GetMapping("/{id}")
    Resource get(@PathVariable UUID id) {
        return rows(" and scim_id=?", List.of(issuer(), id)).stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    @GetMapping
    Page list(
            @RequestParam(defaultValue = "1") int startIndex,
            @RequestParam(defaultValue = "50") int count,
            @RequestParam(required = false) String filter) {
        var args = new ArrayList<Object>();
        args.add(issuer());
        String where = "";
        if (filter != null) {
            var match = FILTER.matcher(filter.strip());
            if (!match.matches()) throw Fault.invalid("仅支持 userName 或 externalId 等值筛选");
            boolean username = match.group(1).equalsIgnoreCase("userName");
            where = username ? " and username=?" : " and scim_external=?";
            args.add(username ? match.group(2).toLowerCase(Locale.ROOT) : match.group(2));
        }
        int total =
                db.queryForObject(
                        "select count(*) from cw_account where scim_issuer=?" + where,
                        Integer.class,
                        args.toArray());
        int first = Math.max(startIndex, 1);
        args.add(Math.clamp(count, 0, 100));
        args.add(first - 1);
        var users = rows(where + " order by username limit ? offset ?", args);
        return new Page(
                List.of("urn:ietf:params:scim:api:messages:2.0:ListResponse"),
                total,
                first,
                users.size(),
                users);
    }

    @PostMapping
    ResponseEntity<Resource> create(@RequestBody JsonNode body) {
        String domain = issuer();
        requireFields(body, Set.of("schemas", "userName", "externalId", "displayName", "active"));
        requireSchema(body, USER);
        if (body.has("active")
                && (!body.path("active").isBoolean() || !body.path("active").booleanValue()))
            throw Fault.invalid("仅支持开通启用的普通账号");
        String name = LoginPolicy.username(body.path("userName").textValue());
        String display =
                LoginPolicy.label(
                        body.has("displayName") ? body.path("displayName").textValue() : name);
        String subject = body.path("externalId").textValue();
        if (subject == null || !subject.matches("[!-~]{1,255}"))
            throw Fault.invalid("externalId 必须是稳定的 OIDC sub");
        UUID id = UUID.randomUUID();
        return actions.transaction(
                () -> {
                    db.update(
                            """
insert into cw_account(username,display_name,oidc_subject,scim_id,scim_issuer,scim_external)
values(?,?,?,?,?,?)
""",
                            name,
                            display,
                            Federation.subject(security.issuer, subject),
                            id,
                            domain,
                            subject);
                    events.add("scim", "SCIM_CREATE", name, true);
                    return ResponseEntity.created(URI.create(BASE + id)).body(get(id));
                });
    }

    @PatchMapping("/{id}")
    Resource retire(@PathVariable UUID id, @RequestBody JsonNode body) {
        validateDeparture(body);
        return actions.transaction(
                () -> {
                    String name = get(id).userName();
                    if (offboarding.directory(name))
                        events.add("scim", "SCIM_OFFBOARD", name, true);
                    return get(id);
                });
    }

    static void validateDeparture(JsonNode body) {
        requireFields(body, Set.of("schemas", "Operations"));
        requireSchema(body, PATCH);
        var operations = body.path("Operations");
        if (!operations.isArray() || operations.size() != 1) throw Fault.invalid("一次只能停用一个目录账号");
        var patch = operations.get(0);
        requireFields(patch, Set.of("op", "path", "value"));
        var value = patch.path("value");
        if (!patch.has("path")) {
            requireFields(value, Set.of("active"));
            value = value.path("active");
        } else if (!"active".equalsIgnoreCase(patch.path("path").textValue()))
            throw Fault.invalid("仅支持停用目录账号");
        if (!"replace".equalsIgnoreCase(patch.path("op").textValue())
                || !value.isBoolean()
                || value.booleanValue()) throw Fault.invalid("仅支持 replace active=false，离职账号不可重新激活");
    }

    private static void requireSchema(JsonNode body, String schema) {
        var schemas = body.path("schemas");
        if (!schemas.isArray() || schemas.size() != 1 || !schema.equals(schemas.get(0).textValue()))
            throw Fault.invalid("SCIM schema 不匹配");
    }

    private static void requireFields(JsonNode body, Set<String> allowed) {
        if (!body.isObject()) throw Fault.invalid("需要 SCIM 对象");
        body.fieldNames()
                .forEachRemaining(
                        key -> {
                            if (!allowed.contains(key)) throw Fault.invalid("不支持的 SCIM 属性");
                        });
    }

    @ExceptionHandler(Fault.class)
    ResponseEntity<?> error(Fault fault) {
        return ResponseEntity.status(fault.status)
                .body(
                        Map.of(
                                "schemas",
                                List.of("urn:ietf:params:scim:api:messages:2.0:Error"),
                                "status",
                                String.valueOf(fault.status),
                                "detail",
                                fault.getMessage()));
    }
}
