import java.nio.file.*;
import io.r2dbc.spi.R2dbcException;
import java.util.*;

import tools.jackson.databind.json.JsonMapper;

/**
 * 只读 MySQL 锁观测；不启用 Performance Schema、不修改数据库设置、不读取会话凭据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/14 09:41 ✾
 */
public class AiMysqlLockSampler {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Map<String, Long> counters(MysqlProbeConnection connection) {
        var values = new TreeMap<String, Long>();
        connection.query(
                "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_time','Innodb_row_lock_waits','Innodb_row_lock_current_waits')",
                row -> Map.entry(row.get(0, String.class), Long.parseLong(row.get(1, String.class))))
                .forEach(entry -> values.put(entry.getKey(), entry.getValue()));
        return values;
    }

    private static void write(java.io.Writer writer, Map<String, ?> values) throws java.io.IOException {
        writer.write(JSON.writeValueAsString(values) + "\n");
        writer.flush();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("Output directory required");
        var folder = Path.of(args[0]);
        Files.createDirectories(folder);
        String url = System.getenv("ARTE_PROBE_R2DBC_URL");
        if (url == null || !url.startsWith("r2dbc:mysql://")) {
            throw new IllegalArgumentException("ARTE_PROBE_R2DBC_URL must be a MySQL R2DBC URL");
        }
        long deadline = System.nanoTime() + (args.length > 1 ? Long.parseLong(args[1]) : 600) * 1_000_000_000L;
        try (var connection = MysqlProbeConnection.open(url, System.getenv("ARTE_PROBE_R2DBC_USERNAME"),
                System.getenv("ARTE_PROBE_R2DBC_PASSWORD"));
             var writer = Files.newBufferedWriter(folder.resolve("mysql-lock-samples.jsonl"))) {
            connection.execute("SET SESSION TRANSACTION READ ONLY");
            boolean performanceSchema = connection.query("SELECT @@performance_schema",
                    row -> row.get(0, Integer.class) != 0).getFirst();
            write(writer, Map.of("kind", "ready", "performanceSchemaEnabled", performanceSchema, "atEpochMs", System.currentTimeMillis()));
            System.out.println("MySQL lock sampler ready");
            for (String group : List.of("single", "concurrent")) {
                while (!Files.exists(folder.resolve(group + "-start.marker")) && System.nanoTime() < deadline)
                    Thread.sleep(25);
                if (System.nanoTime() >= deadline) break;
                var before = counters(connection);
                write(writer, Map.of("kind", "begin", "group", group, "atEpochMs", System.currentTimeMillis(), "counters", before));
                Files.writeString(folder.resolve(group + "-lock-start.ready"), "ready");
                int samples = 0, waitingRows = 0;
                String access = "available";
                while (!Files.exists(folder.resolve(group + "-end.marker")) && System.nanoTime() < deadline) {
                    try {
                        var waiting = connection.query(
                                "SELECT trx_mysql_thread_id FROM information_schema.innodb_trx WHERE trx_state='LOCK WAIT'",
                                row -> row.get(0, Long.class));
                        samples++;
                        waitingRows += waiting.size();
                        if (!waiting.isEmpty())
                            write(writer, Map.of("kind", "wait", "group", group, "atEpochMs", System.currentTimeMillis(), "mysqlConnectionIds", waiting));
                    } catch (R2dbcException denied) {
                        access = denied.getSqlState();
                    }
                    Thread.sleep(100);
                }
                var after = counters(connection);
                var difference = new TreeMap<String, Long>();
                for (String name : List.of("Innodb_row_lock_time", "Innodb_row_lock_waits"))
                    difference.put(name, after.get(name) - before.get(name));
                write(writer, Map.of("kind", "end", "group", group, "atEpochMs", System.currentTimeMillis(), "counters", after,
                        "globalDelta", difference, "samples", samples, "waitingSamples", waitingRows, "transactionAccess", access));
                Files.writeString(folder.resolve(group + "-lock-end.ready"), "ready");
            }
        } catch (R2dbcException failure) {
            System.err.println("MySQL observation unavailable, sqlState=" + failure.getSqlState() + ", vendorCode=" + failure.getErrorCode());
            System.exit(2);
        }
    }
}
