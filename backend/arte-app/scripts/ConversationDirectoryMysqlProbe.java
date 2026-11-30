import java.nio.file.Files;
import java.nio.file.Path;
import io.r2dbc.spi.R2dbcException;
import java.util.*;

/**
 * Read-only directory SQL baseline. No DDL, fixture writes, message reads or credential output.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/15 12:00 ✾
 */
public class ConversationDirectoryMysqlProbe {

    private static String setting(Properties file, String suffix) {
        return System.getenv().getOrDefault("ARTE_PROBE_R2DBC_" + suffix.toUpperCase(Locale.ROOT),
                file.getProperty("probe.r2dbc." + suffix, ""));
    }

    private static String json(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static String statistics(List<Double> values) {
        var sorted = values.stream().sorted().toList();
        return String.format(Locale.ROOT, "{\"samples\":%d,\"p50Ms\":%.3f,\"p95Ms\":%.3f,\"maxMs\":%.3f}",
                sorted.size(), sorted.get((sorted.size() - 1) / 2), sorted.get((int) Math.ceil(sorted.size() * .95) - 1), sorted.getLast());
    }

    private static List<Double> measure(MysqlProbeConnection db, String statement, int count, Object... args) {
        var values = new ArrayList<Double>();
        for (int i = -5; i < count; i++) {
            long started = System.nanoTime();
            db.consume(statement, args);
            if (i >= 0) values.add((System.nanoTime() - started) / 1_000_000.0);
        }
        return values;
    }

    public static void main(String[] args) {
        try {
            var file = new Properties();
            if (args.length > 0) {
                try (var reader = Files.newBufferedReader(Path.of(args[0]))) {
                    file.load(reader);
                }
            }
            int count = args.length > 1 ? Integer.parseInt(args[1]) : 30;
            if (count < 5 || count > 100) throw new IllegalArgumentException("sample count must be 5..100");
            String url = setting(file, "url");
            if (!url.startsWith("r2dbc:mysql://")) throw new IllegalArgumentException("MySQL URL required");
            try (var db = MysqlProbeConnection.open(url, setting(file, "username"), setting(file, "password"))) {
                db.execute("START TRANSACTION READ ONLY");
                boolean present = db.query("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='arte_ai_conversation_metadata'",
                        row -> row.get(0, Long.class)).getFirst() == 1L;
                if (!present) {
                    System.out.println("{\"readOnly\":true,\"metadataTablePresent\":false,\"measured\":false,\"reason\":\"migration_required\"}");
                    db.execute("ROLLBACK");
                    return;
                }
                long total = db.query("SELECT COUNT(*) FROM arte_ai_conversation_metadata", row -> row.get(0, Long.class)).getFirst();
                var largest = db.query("SELECT owner_key,COUNT(*) c FROM arte_ai_conversation_metadata WHERE active=1 GROUP BY owner_key ORDER BY c DESC LIMIT 1",
                        row -> Map.entry(row.get(0, String.class), row.get(1, Long.class)));
                if (largest.isEmpty()) {
                    System.out.println("{\"readOnly\":true,\"metadataTablePresent\":true,\"metadataRows\":" + total + ",\"measured\":false,\"reason\":\"no_active_metadata\"}");
                    db.execute("ROLLBACK");
                    return;
                }
                var owner = largest.getFirst();
                record Cursor(long sort, String id) {}
                String columns = "id_key,owner_key,conversation_id,title,metadata_version,pinned,title_manually_edited,auto_title_resolved,preview_text,user_message_count,last_message_micros,sort_micros,created_micros,statistics_ready";
                String base = "SELECT " + columns + " FROM arte_ai_conversation_metadata WHERE owner_key=? AND pinned=0 AND active=1";
                String order = " ORDER BY sort_micros DESC,conversation_id DESC LIMIT 21";
                String nextPage = base + " AND (sort_micros < ? OR (sort_micros=? AND conversation_id < ?))" + order;
                var plans = new ArrayList<String>();
                for (String sql : List.of(base + order, nextPage)) {
                    Object[] binds = sql.equals(nextPage)
                            ? new Object[]{owner.getKey(), Long.MAX_VALUE, Long.MAX_VALUE, "probe"}
                            : new Object[]{owner.getKey()};
                    plans.addAll(db.query("EXPLAIN " + sql, row ->
                            "{\"type\":" + json(Objects.toString(row.get("type", String.class), "")) + ",\"key\":" + json(Objects.toString(row.get("key", String.class), ""))
                                    + ",\"estimatedRows\":" + Objects.requireNonNullElse(row.get("rows", Long.class), 0L)
                                    + ",\"extra\":" + json(Objects.toString(row.get("Extra", String.class), "")) + "}", binds));
                }
                List<Double> first = measure(db, base + order, count, owner.getKey());
                var firstPage = db.query(base + order, row -> new Cursor(row.get("sort_micros", Long.class),
                        row.get("conversation_id", String.class)), owner.getKey());
                String continuation = "null";
                if (!firstPage.isEmpty()) {
                    var cursor = firstPage.getLast();
                    continuation = statistics(measure(db, nextPage, count, owner.getKey(), cursor.sort(), cursor.sort(), cursor.id()));
                }
                System.out.println("{\"readOnly\":true,\"metadataTablePresent\":true,\"measured\":true,\"metadataRows\":" + total
                        + ",\"largestActiveOwnerRows\":" + owner.getValue() + ",\"selection\":\"largest_active_owner\",\"r2dbcIncludesNetwork\":true,\"pooledAcquisitionMeasured\":false"
                        + ",\"firstPageSql\":" + statistics(first) + ",\"continuationSql\":" + continuation + ",\"plans\":[" + String.join(",", plans) + "]}");
                db.execute("ROLLBACK");
            }
        } catch (Exception failure) {
            System.err.println("CONVERSATION_DIRECTORY_PROBE_FAILED type=" + failure.getClass().getSimpleName()
                    + (failure instanceof R2dbcException sql ? " sqlState=" + sql.getSqlState() + " vendorCode=" + sql.getErrorCode() : ""));
            System.exit(1);
        }
    }
}
