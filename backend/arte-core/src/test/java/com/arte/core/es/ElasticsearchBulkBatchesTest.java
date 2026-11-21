package com.arte.core.es;

import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.json.jackson.Jackson3JsonpMapper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证 Elasticsearch 批次操作数与编码字节的上限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 22:50 ✾
 */
class ElasticsearchBulkBatchesTest {
    private final Jackson3JsonpMapper mapper = new Jackson3JsonpMapper(JsonMapper.builder().build());

    @Test
    void preservesOrderWhenOperationsExceedTheCountBound() {
        var operations = IntStream.range(0, 101).mapToObj(id -> document(Integer.toString(id), "内容")).toList();
        var batches = ElasticsearchBulkBatches.partition(operations, mapper);
        assertEquals(List.of(100, 1), batches.stream().map(List::size).toList());
        assertEquals(operations, batches.stream().flatMap(List::stream).toList());
    }

    @Test
    void boundsActualUtf8BytesAndRejectsUnsendableDocuments() {
        String body = "字".repeat(1_500_000);
        var batches = ElasticsearchBulkBatches.partition(List.of(document("a", body), document("b", body)), mapper);
        assertEquals(List.of(1, 1), batches.stream().map(List::size).toList());
        assertThrows(IllegalArgumentException.class, () ->
                ElasticsearchBulkBatches.partition(List.of(document("c", body.repeat(2))), mapper));
    }

    private static BulkOperation document(String id, String body) {
        return BulkOperation.of(op -> op.index(index -> index.index("arte-test").id(id).document(Map.of("body", body))));
    }
}
