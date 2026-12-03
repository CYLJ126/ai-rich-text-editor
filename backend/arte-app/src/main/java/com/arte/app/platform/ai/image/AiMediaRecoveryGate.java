package com.arte.app.platform.ai.image;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * 恢复实例在监听端口和启动 Worker 前核验独立检查点，并从恢复卷清理重放后已失效的媒体对象。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 19:15 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.recovery.enabled", havingValue = "true")
final class AiMediaRecoveryGate implements SmartInitializingSingleton {
    private static final Duration QUERY_LIMIT = Duration.ofSeconds(20);
    private static final int BATCH = 256;
    private final DatabaseClient database;
    private final String checkpointPath;
    private final Path root;

    AiMediaRecoveryGate(DatabaseClient database, @Value("${arte.recovery.checkpoint:}") String checkpointPath,
                        @Value("${arte.ai.images.local-root:./data/ai-images}") String directory) {
        this.database = database;
        this.checkpointPath = checkpointPath;
        this.root = Path.of(directory).toAbsolutePath().normalize();
    }

    @Override
    public void afterSingletonsInstantiated() {
        try {
            requireReplay();
            removeUnrecordedFiles();
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("ARTE_RECOVERY_ISOLATED: unable to verify replay and restored media", failure);
        }
    }

    private void requireReplay() throws IOException {
        if (checkpointPath.isBlank()) {
            throw new IOException("Recovery checkpoint must come from the separately retained evidence");
        }
        Path checkpoint = Path.of(checkpointPath);
        if (!Files.isRegularFile(checkpoint) || Files.size(checkpoint) > 1024 * 1024) {
            throw new IOException("Recovery checkpoint is unavailable or oversized");
        }
        Properties evidence = new Properties();
        try (BufferedReader input = Files.newBufferedReader(checkpoint)) {
            evidence.load(input);
        }
        String schema = evidence.getProperty("database", "");
        String source = UUID.fromString(evidence.getProperty("source", "")).toString();
        String target = UUID.fromString(evidence.getProperty("target", "")).toString();
        String gtid = evidence.getProperty("gtid", "").strip();
        if (!"1".equals(evidence.getProperty("format")) || schema.isBlank() || source.equals(target) || gtid.isBlank()) {
            throw new IOException("Incomplete recovery checkpoint or source and target are the same");
        }
        Boolean replayed = database.sql("""
                SELECT 1 WHERE DATABASE() = :schema AND @@GLOBAL.server_uuid = :target
                    AND @@GLOBAL.gtid_mode = 'ON' AND GTID_SUBSET(:gtid, @@GLOBAL.gtid_executed) = 1
                """).bind("schema", schema).bind("target", target).bind("gtid", gtid).mapValue(Integer.class).one()
                .hasElement().block(QUERY_LIMIT);
        if (!Boolean.TRUE.equals(replayed)) {
            throw new IOException("Recovery target has not replayed the approved checkpoint");
        }
    }

    private void removeUnrecordedFiles() throws IOException {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) {
            throw new IOException("The isolated media restore volume must be mounted");
        }
        AiLocalImages storage = new AiLocalImages("local", root.toString());
        try (Stream<Path> tree = Files.walk(root, 6)) {
            Iterator<Path> files = tree.filter(file -> Files.isRegularFile(file, NOFOLLOW_LINKS)).iterator();
            List<String> batch = new ArrayList<>(BATCH);
            while (files.hasNext()) {
                String key = root.relativize(files.next()).toString();
                if (AiImageFiles.validObjectKey(key)) {
                    batch.add(key);
                }
                if (batch.size() == BATCH) {
                    removeUnrecordedBatch(storage, batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                removeUnrecordedBatch(storage, batch);
            }
        }
    }

    private void removeUnrecordedBatch(AiLocalImages storage, List<String> keys) {
        Set<String> retained = database.sql("""
                SELECT object_key FROM arte_ai_image WHERE backend = 'local' AND object_key IN (:keys)
                """).bind("keys", keys).mapValue(String.class).all().collect(java.util.stream.Collectors.toSet()).block(QUERY_LIMIT);
        if (retained == null) {
            throw new IllegalStateException("Unable to read the restored media inventory");
        }
        for (String key : keys) {
            if (!retained.contains(key)) {
                storage.delete(key);
            }
        }
    }
}
