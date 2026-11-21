package com.arte.core.es;

import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.util.BinaryData;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 按实际 NDJSON 字节和操作数划分有序的 Elasticsearch 批次。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 22:50 ✾
 */
public final class ElasticsearchBulkBatches {
    private static final int MAX_OPERATIONS = 100;
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private ElasticsearchBulkBatches() {
    }

    public static List<List<BulkOperation>> partition(List<BulkOperation> operations, JsonpMapper mapper) {
        var batches = new ArrayList<List<BulkOperation>>();
        var batch = new ArrayList<BulkOperation>();
        long bytes = 0;
        for (BulkOperation operation : operations) {
            long size = encodedSize(operation, mapper);
            if (size > MAX_BYTES) throw new IllegalArgumentException("Elasticsearch bulk operation too large");
            if (batch.size() == MAX_OPERATIONS || size > MAX_BYTES - bytes) {
                batches.add(List.copyOf(batch));
                batch.clear();
                bytes = 0;
            }
            batch.add(operation);
            bytes += size;
        }
        if (!batch.isEmpty()) batches.add(List.copyOf(batch));
        return List.copyOf(batches);
    }

    private static long encodedSize(BulkOperation operation, JsonpMapper mapper) {
        long bytes = 0;
        var lines = operation._serializables();
        while (lines.hasNext()) {
            var value = lines.next();
            if (value == null) continue;
            long size = value instanceof BinaryData binary ? binary.size()
                    : JsonpUtils.toJsonString(value, mapper).getBytes(StandardCharsets.UTF_8).length;
            if (size < 0) throw new IllegalArgumentException("Elasticsearch bulk operation has unknown size");
            bytes = Math.addExact(bytes, Math.addExact(size, 1));
        }
        return bytes;
    }
}
