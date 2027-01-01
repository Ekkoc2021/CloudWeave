import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;

/**
 * Local provisioning only. Run as a JDK 21 source file with the PostgreSQL JDBC jar on -cp.
 * Never replace a role, rotate an existing password, remove data, or accept arbitrary target names.
 */
class PrepareReservation {
    private final String url;
    private final Path secrets;

    PrepareReservation(int port, Path secrets) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid PostgreSQL port");
        this.url = "jdbc:postgresql://127.0.0.1:" + port + "/";
        this.secrets = secrets;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || !List.of("local", "acceptance", "domains111", "domains118", "test").contains(args[0])) {
            throw new IllegalArgumentException("Expected local|acceptance|domains111|domains118|test port admin adminPasswordFile secretDirectory");
        }
        var setup = new PrepareReservation(Integer.parseInt(args[1]), Path.of(args[4]));
        Files.createDirectories(setup.secrets);
        var databases = switch (args[0]) {
            case "local" -> List.of("cw_msr", "cw_msm");
            case "acceptance" -> List.of("cw_accept87_r", "cw_accept87_m");
            case "domains111" -> List.of("cw_schema_105final_r", "cw_schema_105final_m");
            case "domains118" -> List.of("cw_schema_118a_r", "cw_schema_118a_m");
            case "test" -> List.of("cw_tcc_test_r", "cw_tcc_test_m");
            default -> throw new IllegalArgumentException("Unknown local database pair");
        };
        String password = Files.readString(Path.of(args[3])).trim();
        try (var admin = DriverManager.getConnection(setup.url + "postgres", args[2], password)) {
            for (String name : databases) setup.provision(admin, name);
            for (String owner : databases) {
                for (String sibling : databases) {
                    if (!owner.equals(sibling)) setup.verifyIsolation(admin, owner, sibling);
                }
            }
        }
    }

    private void provision(Connection admin, String name) throws Exception {
        Path file = secrets.resolve(name + ".pw");
        boolean exists = flag(admin, "select exists(select from pg_roles where rolname=?)", name);
        if (exists && !Files.isRegularFile(file)) {
            throw new IllegalStateException("Existing role without matching secret file: " + name);
        }
        if (!Files.exists(file)) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            if (Files.getFileStore(secrets).supportsFileAttributeView("posix")) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createFile(file);
            }
            Files.writeString(file, HexFormat.of().formatHex(random), StandardOpenOption.WRITE);
        }
        String password = Files.readString(file).trim();
        if (!password.matches("[a-f0-9]{64}")) throw new IllegalStateException("Unexpected secret file format");

        // Identifiers come from the fixed list above. The password consists solely of generated hex digits.
        try (var ddl = admin.createStatement()) {
            if (!exists) ddl.execute("create role " + name
                    + " login nosuperuser nocreatedb nocreaterole noreplication nobypassrls password '" + password + "'");
            if (!flag(admin, """
                    select exists(select from pg_roles where rolname=? and rolcanlogin and not
                        (rolsuper or rolcreatedb or rolcreaterole or rolreplication or rolbypassrls))
                    """, name)) throw new IllegalStateException("Unsafe role attributes: " + name);
            if (!flag(admin, "select exists(select from pg_database where datname=?)", name)) {
                ddl.execute("create database " + name + " owner " + name);
                ddl.execute("revoke connect,temporary on database " + name + " from public");
            }
        }
        try (var own = DriverManager.getConnection(url + name, name, password)) {
            if (!flag(own, """
                    select exists(select from pg_database where datname=current_database() and datname=?
                        and pg_get_userbyid(datdba)=current_user)
                    """, name)) throw new IllegalStateException("Database owner mismatch: " + name);
            System.out.println("Verified database and role " + name);
        }
    }

    private void verifyIsolation(Connection admin, String user, String other) throws SQLException {
        try (var query = admin.prepareStatement("select has_database_privilege(?, ?, 'CONNECT')")) {
            query.setString(1, user);
            query.setString(2, other);
            try (var result = query.executeQuery()) {
                if (!result.next() || result.getBoolean(1)) {
                    throw new IllegalStateException("Unexpected cross-domain connect privilege for " + user);
                }
                System.out.println("Verified " + user + " cannot connect to " + other);
            }
        }
    }

    private boolean flag(Connection admin, String sql, String name) throws SQLException {
        try (var query = admin.prepareStatement(sql)) {
            query.setString(1, name);
            try (var result = query.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        }
    }
}
