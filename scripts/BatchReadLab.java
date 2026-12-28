import java.sql.*;
import java.util.*;

/** Lab-only comparison. One project, stable read-only transaction, eight active version copies. */
public class BatchReadLab {
    private static final String BASE = """
        select r.resource_key, v.config::text from cw_resource r
        join cw_resource_version v using (project,kind,resource_key,revision)
        where r.project='line-a' and r.enabled and (r.kind,r.resource_key) in (
        """;
    record Key(String kind, String key) {}

    static PreparedStatement query(Connection c, int count) throws SQLException {
        return c.prepareStatement(BASE + String.join(",", Collections.nCopies(count, "(?,?)")) +
                ") order by r.kind,r.resource_key");
    }

    static List<String> fetch(PreparedStatement statement, List<Key> keys) throws SQLException {
        int i = 1;
        for (var key : keys) {
            statement.setString(i++, key.kind());
            statement.setString(i++, key.key());
        }
        var result = new ArrayList<String>();
        try (var rows = statement.executeQuery()) {
            while (rows.next()) result.add(rows.getString(1) + "\n" + rows.getString(2));
        }
        return result;
    }

    public static void main(String[] args) throws SQLException {
        if (!"isolated".equals(System.getenv("CW_SOAK"))) throw new IllegalArgumentException("lab only");
        try (var c = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:55480/cloudweave?connectTimeout=4&socketTimeout=10",
                "cloudweave",System.getenv("CW_DB_PASSWORD"))) {
            c.setReadOnly(true);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            var keys = new ArrayList<Key>();
            try (var statement = c.createStatement(); var rows = statement.executeQuery("""
                select kind,resource_key from cw_resource
                where project='line-a' and enabled order by kind,resource_key limit 8
                """)) {
                while (rows.next()) keys.add(new Key(rows.getString(1), rows.getString(2)));
            }
            if (keys.size() < 4) throw new IllegalStateException("provision the fixtures first");
            try (var single=query(c,1); var batch=query(c,keys.size())) {
                var expected = fetch(batch,keys);
                if (expected.size()!=keys.size()) throw new IllegalStateException("incomplete");
                System.out.println("round,width,mode,us");
                for (int i=-6; i<40; i++) {
                    for (int j=0; j<2; j++) {
                        boolean grouped = (i+j)%2==0;
                        long start=System.nanoTime();
                        var values=new ArrayList<String>();
                        if (grouped) values.addAll(fetch(batch,keys));
                        else for (Key key:keys) values.addAll(fetch(single,List.of(key)));
                        long us=(System.nanoTime()-start)/1000;
                        if (!values.equals(expected)) throw new IllegalStateException("different results");
                        System.out.printf(Locale.ROOT,"%d,%d,%s,%d%n",i,keys.size(),grouped?"batch":"single",us);
                    }
                }
            }
            c.rollback();
        }
    }
}
