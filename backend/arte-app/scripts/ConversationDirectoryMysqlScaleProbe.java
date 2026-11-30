import java.nio.file.Files;
import java.nio.file.Path;
import io.r2dbc.spi.R2dbcException;
import java.util.*;

/**
 * Synthetic SQL capacity baseline in a connection-local temporary table on loopback MySQL only.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/15 13:50 ✾
 */
public class ConversationDirectoryMysqlScaleProbe {
    static final String TABLE = "arte_layout_metadata_probe";
    static final String COLUMNS = "id_key,owner_key,conversation_id,title,metadata_version,pinned,title_manually_edited,auto_title_resolved,preview_text,user_message_count,last_message_micros,sort_micros,created_micros,statistics_ready";
    static final String BASE = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE owner_key='layout-probe' AND pinned=? AND active=1";
    static final String ORDER = " ORDER BY sort_micros DESC,conversation_id DESC LIMIT ?";

    static String measure(Runnable operation, int samples) {
        var values = new ArrayList<Double>();
        for (int i = -5; i < samples; i++) {
            long started = System.nanoTime();
            operation.run();
            if (i >= 0) values.add((System.nanoTime() - started) / 1_000_000.0);
        }
        Collections.sort(values);
        return String.format(Locale.ROOT, "{\"samples\":%d,\"p50Ms\":%.3f,\"p95Ms\":%.3f,\"maxMs\":%.3f}",
                samples, values.get((int) Math.ceil(samples * .5) - 1), values.get((int) Math.ceil(samples * .95) - 1), values.getLast());
    }

    public static void main(String[] args) {
        try {
            var config = new Properties();
            try (var file = Files.newBufferedReader(Path.of(args[0]))) {
                config.load(file);
            }
            String url = config.getProperty("probe.r2dbc.url", "");
            if (!(url.startsWith("r2dbc:mysql://127.0.0.1:") || url.startsWith("r2dbc:mysql://localhost:")))
                throw new IllegalArgumentException("Dedicated loopback MySQL required");
            int samples = args.length > 2 ? Integer.parseInt(args[2]) : 30;
            if (samples < 5 || samples > 100) throw new IllegalArgumentException("samples must be 5..100");
            String ddl = Files.readString(Path.of(args[1]));
            int start = ddl.indexOf("create table arte_ai_conversation_metadata");
            ddl = ddl.substring(start, ddl.indexOf(';', start));
            ddl = ddl.replace("create table arte_ai_conversation_metadata", "create temporary table " + TABLE);
            var cases = new ArrayList<String>();
            try (var db = MysqlProbeConnection.open(url, config.getProperty("probe.r2dbc.username"),
                    config.getProperty("probe.r2dbc.password"))) {
                db.execute(ddl);
                String insert = "INSERT INTO " + TABLE + """
                         (id_key,owner_key,conversation_id,title,active,metadata_version,pinned,title_manually_edited,
                          auto_title_resolved,preview_text,user_message_count,last_message_micros,sort_micros,created_micros,statistics_ready)
                         VALUES (?, 'layout-probe', ?, '合成会话', 1, 0, ?, 0, 1, '合成问题摘要', ?, ?, ?, 1, 1)
                        """;
                String total = "SELECT COUNT(*) FROM " + TABLE + " WHERE owner_key='layout-probe' AND pinned=? AND active=1";
                String next = BASE + " AND (sort_micros < ? OR (sort_micros=? AND conversation_id < ?))" + ORDER;
                for (int count : new int[]{1000, 10000})
                    for (int pins : new int[]{0, 7})
                        for (int messages : new int[]{0, 10000}) {
                            db.execute("TRUNCATE TABLE " + TABLE);
                            db.execute("START TRANSACTION");
                            var batch = new ArrayList<Object[]>(500);
                            for (int n = 0; n < count; n++) {
                                String id = String.format(Locale.ROOT, "%064d", n);
                                batch.add(new Object[]{id, "synthetic-" + id, n < pins, messages, count - n, count - n});
                                if (batch.size() == 500) {
                                    db.batch(insert, batch);
                                    batch.clear();
                                }
                            }
                            if (!batch.isEmpty()) db.batch(insert, batch);
                            db.execute("COMMIT");
                            String window = measure(() -> {
                                for (boolean pinned : new boolean[]{true, false}) {
                                    db.consume(BASE + ORDER, pinned, pinned ? 8 : 21);
                                    db.consume(total, pinned);
                                }
                            }, samples);
                            String cursor = "synthetic-" + String.format(Locale.ROOT, "%064d", count / 2);
                            String continuation = measure(() -> db.consume(next, false, count / 2, count / 2, cursor, 21), samples);
                            String index = db.query("EXPLAIN " + BASE.replace("?", "0") + ORDER.replace("?", "21"),
                                    row -> Objects.toString(row.get("key", String.class), "")).getFirst();
                            cases.add("{\"rows\":" + count + ",\"pins\":" + pins + ",\"projectedUserMessagesPerConversation\":" + messages
                                    + ",\"firstWindowSqlStatements\":4,\"continuationSqlStatements\":1,\"index\":\"" + index
                                    + "\",\"firstWindow\":" + window + ",\"continuation\":" + continuation + "}");
                        }
                // TEMPORARY table is automatically removed when this connection closes.
            }
            System.out.println("{\"temporaryTableOnly\":true,\"loopbackMySqlOnly\":true,\"httpOrAuthorizationMeasured\":false,\"messageBodiesCreated\":false,\"cases\":[" + String.join(",", cases) + "]}");
        } catch (Exception error) {
            System.err.println("MYSQL_SCALE_PROBE_FAILED type=" + error.getClass().getSimpleName()
                    + (error instanceof R2dbcException sql ? " sqlState=" + sql.getSqlState() : ""));
            System.exit(1);
        }
    }
}
