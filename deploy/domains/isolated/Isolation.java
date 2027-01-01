import org.flywaydb.core.Flyway;
import org.postgresql.util.PasswordUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/** Fresh V42 rehearsal only. All DDL runs as the installer, never as a service. */
public final class Isolation {
    static final List<String> DOMAINS = List.of("iam", "studio", "model", "runtime", "knowledge", "tool", "evaluation");
    static final List<String> ONLINE = List.of("runtime", "online_model", "online_knowledge");
    static final List<String> MAIN = DOMAINS.stream().filter(d -> !d.equals("runtime")).toList();
    static final Map<String, String> HOT = Map.of("cw_library_charge", "online_knowledge", "cw_breaker", "online_model");
    static final Map<String, String> HOME = new TreeMap<>(), RIGHTS = new TreeMap<>();
    static final Map<String, String> PRIV = Map.of("S","SELECT","I","INSERT","U","UPDATE","D","DELETE");
    static final Pattern GRANT = Pattern.compile("([SIUD])(\\([a-z_,]+\\))?");
    static String database, url;
    static Path home;
    final Connection conn;
    final boolean online;
    final String db;
    final List<String> clients;
    final Map<String, Map<String,String>> acl = new TreeMap<>();
    final Map<String, Set<String>> procedures = new TreeMap<>();

    Isolation(Connection conn, boolean online) {
        this.conn = conn;
        this.online = online;
        db = online ? database + "_online" : database;
        clients = online ? ONLINE : MAIN;
        for (String d : clients) {
            acl.put(d, new TreeMap<>());
            procedures.put(d, new TreeSet<>());
        }
        HOME.forEach((table, domain) -> {
            String client = HOT.getOrDefault(table, domain);
            if (clients.contains(client)) permit(client, schema(client) + "." + table, RIGHTS.get(table));
        });
        Layout.localPermissions(this);
    }

    static String schema(String client) { return client.startsWith("online_") ? "online" : client; }
    String login(String client) { return db + "_" + client.replace("online_", ""); }
    String owner(String client) { return login(client) + "_owner"; }
    static String env(String key) { return Objects.requireNonNull(System.getenv(key), key); }
    static String password(String client) { return env("CW_" + client.toUpperCase(Locale.ROOT) + "_DB_PASSWORD"); }
    static Connection admin(String target) throws SQLException {
        return DriverManager.getConnection(url + target, env("CW_DB_USER"), env("CW_DB_PASSWORD"));
    }
    static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { s.execute(sql); }
    }
    void exec(String sql) throws SQLException { execute(conn, sql); }
    static String file(String name) throws Exception { return Files.readString(Path.of(name)); }
    static List<String> values(Connection c, String sql) throws SQLException {
        var result = new ArrayList<String>();
        try (var s = c.createStatement(); var rs = s.executeQuery(sql)) {
            while (rs.next()) result.add(rs.getString(1));
        }
        return result;
    }
    List<String> list(String sql) throws SQLException { return values(conn, sql); }
    String one(String sql) throws SQLException {
        var rows = list(sql);
        check(rows.size() == 1, "Expected a single record for " + sql);
        return rows.getFirst();
    }
    void permit(String client, String object, String rights) {
        var m = GRANT.matcher(rights);
        int end = 0;
        while (m.find()) {
            check(m.start() == end, "Malformed grant " + object);
            end = m.end();
        }
        check(end > 0 && end == rights.length() && acl.get(client).put(object, rights) == null,
                "Missing or duplicate grant " + client + " " + object);
    }
    static void readMatrix() throws Exception {
        var lines = Files.readAllLines(Path.of("../database/access.tsv"));
        var header = List.of(lines.removeFirst().split("\t"));
        check(header.subList(2,9).equals(DOMAINS), "Review V42 column order");
        for (String line : lines) {
            var f = line.split("\t");
            check(f[0].matches("cw_[a-z_]+") && DOMAINS.contains(f[1]) && HOME.put(f[0], f[1]) == null,
                    "Review V42 access row " + f[0]);
            for (String other : DOMAINS)
                if (!other.equals(f[1])) check(f[header.indexOf(other)].equals("-"),
                        "Non-owner grant for " + f[0] + " -> " + other);
            RIGHTS.put(f[0], f[header.indexOf(f[1])]);
        }
        check(HOME.size() == 82 && Collections.frequency(HOME.values(),"runtime") == 16, "Unexpected V42 inventory");
    }

    static void createFresh(boolean seed) throws Exception {
        try (var c = admin("postgres")) {
            var existing = values(c, "select datname from pg_database where datname in ('" + database + "','"
                    + database + "_online')");
            check(existing.isEmpty(), "Refuse to reuse a database " + existing);
            execute(c, "create database " + database + " template template0 encoding 'UTF8'");
            execute(c, "revoke all on database " + database + " from public");
        }
        var path = Path.of("../../../server/src/main/resources/db/migration").toAbsolutePath().normalize();
        var flyway = Flyway.configure().dataSource(url + database,env("CW_DB_USER"),env("CW_DB_PASSWORD"))
                .locations("filesystem:" + path).target("42").cleanDisabled(true).load();
        flyway.migrate();
        check(flyway.info().current().getVersion().toString().equals("42"), "Expected Flyway V42");
        try (var c = admin(database)) {
            var s = new Isolation(c,false);
            s.exec("revoke all on schema public from public");
            if (seed) {
                s.exec(file("../database/fixture.sql"));
                s.exec(file("seed.sql"));
            }
            check(new TreeSet<>(s.list("select tablename from pg_tables where schemaname='public' "
                    + "and left(tablename,3)='cw_'")).equals(HOME.keySet()), "V42 table inventory drift");
            Partition.foreignKeys(s, false);
            var original = new TreeMap<String,String>();
            for (String table : HOME.keySet()) original.put(table, s.fingerprint("public." + table));
            original.put("cw_request_second", s.fingerprint("public.cw_quota_second", "metric='requests'"));
            original.put("cw_ingest_delivery", s.fingerprint("public.cw_job_outbox", "kind='INGEST'"));
            original.put("cw_assessment_delivery", s.fingerprint("public.cw_job_outbox", "kind='EVAL'"));
            original.put("cw_quota_second", s.fingerprint("public.cw_quota_second", "metric='tokens'"));
            save("before.tsv", original);
        }
        try (var c = admin("postgres")) {
            execute(c, "create database " + database + "_online template " + database);
            execute(c, "revoke all on database " + database + "_online from public");
        }
        var after = new TreeMap<String,String>();
        for (boolean online : List.of(false,true)) {
            try (var c = admin(database + (online ? "_online" : ""))) {
                var s = new Isolation(c,online);
                c.setAutoCommit(false);
                s.install();
                for (var item : HOME.entrySet()) {
                    String client = HOT.getOrDefault(item.getKey(), item.getValue());
                    if (s.clients.contains(client))
                        after.put(item.getKey(), s.fingerprint(schema(client) + "." + item.getKey()));
                }
                if (online) after.put("cw_request_second", s.fingerprint("runtime.cw_request_second"));
                else {
                    after.put("cw_ingest_delivery", s.fingerprint("knowledge.cw_ingest_delivery"));
                    after.put("cw_assessment_delivery", s.fingerprint("evaluation.cw_assessment_delivery"));
                }
                c.commit();
            }
        }
        save("after.tsv", after);
        check(Files.mismatch(home.resolve("before.tsv"), home.resolve("after.tsv")) == -1, "V42 data drift");
        System.out.println("PASS V42 data fingerprints and owned sequence values, 82 sources including split seconds and both delivery queues");
        // No password login before both transactions and fingerprints have passed.
        allowLogins(true);
    }

    static void allowLogins(boolean enabled) throws Exception {
        try (var c = admin("postgres")) {
            c.setAutoCommit(false);
            for (boolean online : List.of(false,true)) {
                var s = new Isolation(c,online);
                for (String client : s.clients)
                    execute(c, "alter role " + s.login(client) + (enabled ? " login" : " nologin"));
            }
            c.commit();
        }
    }

    static void save(String name, Map<String,String> rows) throws Exception {
        Files.write(home.resolve(name), rows.entrySet().stream().map(e -> e.getKey() + "\t" + e.getValue()).toList());
    }
    String fingerprint(String object) throws Exception { return fingerprint(object,"true"); }
    String fingerprint(String object, String predicate) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        long count = 0;
        try (var s = conn.createStatement()) {
            s.setFetchSize(256);
            try (var r = s.executeQuery("select sha256(convert_to(to_jsonb(t)::text,'UTF8')) from " + object
                    + " t where " + predicate + " order by 1")) {
                while (r.next()) {
                    sha.update(r.getBytes(1));
                    count++;
                }
            }
        }
        var result = new StringBuilder(count + "\t" + HexFormat.of().formatHex(sha.digest()));
        for (var seq : list("select pg_get_serial_sequence('" + object + "',attname) from pg_attribute where "
                + "attrelid='" + object + "'::regclass and attnum>0 and not attisdropped order by attnum")) {
            if (seq != null) result.append("\t").append(one("select last_value||':'||is_called from " + seq));
        }
        return result.toString();
    }

    void install() throws Exception {
        for (String client : clients) {
            String options = " nologin nosuperuser nocreatedb nocreaterole noinherit noreplication nobypassrls";
            String secret = PasswordUtil.encodeScramSha256(password(client).toCharArray());
            String user = login(client), schema = schema(client);
            exec("create role " + owner(client) + options);
            exec("create role " + user + options + " password '" + secret + "'");
            if (!schema.equals("online")) exec("create schema " + schema + " authorization " + owner(client));
            exec("alter role " + user + " in database " + db + " set search_path=pg_catalog," + schema + ",public");
            exec("grant connect on database " + db + " to " + user);
            exec("grant usage on schema public to " + user);
        }
        if (online) {
            exec("create schema online");
            exec("create schema cw_online_guard authorization " + owner("runtime"));
        }
        Partition.move(this);
        if (!online) exec(file("identity.sql"));
        Layout.create(this);
        for (String client : clients) {
            String user = login(client);
            exec("grant usage on schema " + schema(client) + " to " + user);
            if (client.equals("runtime")) exec("grant usage on schema online,cw_online_guard to " + user);
            for (var item : acl.get(client).entrySet()) {
                var rights = new ArrayList<String>();
                var m = GRANT.matcher(item.getValue());
                while (m.find()) rights.add(PRIV.get(m.group(1)) + (m.group(2) == null ? "" : m.group(2)));
                exec("grant " + String.join(",", rights) + " on " + item.getKey() + " to " + user);
            }
            for (var fn : procedures.get(client))
                exec("grant execute on function " + fn + " to " + user);
        }
    }
    public static void main(String[] args) throws Exception {
        String action = args[0];
        database = args[1];
        home = Path.of(args[3]);
        check(database.matches("cw_schema_[a-z0-9_]{1,26}") && !database.endsWith("_online")
                && args[2].matches("\\d{1,5}"), "Invalid target");
        url = "jdbc:postgresql://127.0.0.1:" + args[2] + "/";
        readMatrix();
        switch (action) {
            case "bootstrap", "rehearse" -> createFresh(action.equals("rehearse"));
            case "verify" -> { }
            default -> throw new IllegalArgumentException("No destructive operations supported");
        }
        try {
            for (boolean online : List.of(false,true)) {
                try (var c = admin(database + (online ? "_online" : ""))) {
                    var s = new Isolation(c,online);
                    Verify.run(s,action.equals("rehearse"));
                }
            }
        } catch (Exception failure) {
            // Only seal roles just created by this invocation. A read-only verification never
            // changes the availability or credentials of an existing pair.
            if (!action.equals("verify")) {
                try { allowLogins(false); }
                catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }
}
