package com.arte.app.service.base;

import cn.hutool.core.util.StrUtil;
import com.arte.app.api.base.SummaryService;
import com.arte.app.common.enums.SummaryOperationTypeEnum;
import com.arte.app.pojo.base.SummaryDto;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.FormatUtil;
import jakarta.annotation.Resource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * @author zhangsc
 * @since 2025/9/27 14:39
 */
@Service
public class SummaryServiceImpl implements SummaryService {

    private static final String BY_TARGET = """
            SELECT id, target_id, type, content FROM arte_base_summary WHERE target_id = :targetId AND type = :type
            """;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner transactions;

    @Override
    public Mono<Boolean> saveSummary(SummaryDto summary) {
        int targetId = summary.getTargetId();
        String type = summary.getType();
        Integer requestedId = summary.getId();
        String content = summary.getContent();
        return transactions.required(() -> {
            String sql = BY_TARGET + (requestedId == null ? " FOR UPDATE" : " AND id = :id FOR UPDATE");
            var match = databaseClient.sql(sql).bind("targetId", targetId).bind("type", type);
            if (requestedId != null) match = match.bind("id", requestedId);
            return match.mapValue(Integer.class).one()
                    .flatMap(id -> databaseClient.sql("UPDATE arte_base_summary SET content = :content WHERE id = :id")
                            .bind("content", StrUtil.nullToEmpty(content)).bind("id", id).fetch().rowsUpdated()
                            .map(rows -> rows == 1))
                    .switchIfEmpty(Mono.defer(() -> insert(targetId, type, requestedId, content)));
        });
    }

    private Mono<Boolean> insert(int targetId, String type, Integer requestedId, String content) {
        if (content == null) return Mono.error(new IllegalArgumentException("error.field.summaryContentRequired"));
        String sql = requestedId == null
                ? "INSERT INTO arte_base_summary (target_id, type, content) VALUES (:targetId, :type, :content)"
                : "INSERT INTO arte_base_summary (id, target_id, type, content) VALUES (:id, :targetId, :type, :content)";
        var insert = databaseClient.sql(sql).bind("targetId", targetId).bind("type", type).bind("content", content);
        if (requestedId != null) insert = insert.bind("id", requestedId);
        return insert.fetch().rowsUpdated().map(rows -> rows == 1);
    }

    @Override
    public Mono<SummaryDto> getSummaryByTargetIdAndType(Integer id, String type) {
        return databaseClient.sql(BY_TARGET).bind("targetId", id).bind("type", type)
                .map((row, metadata) -> {
                    var summary = new SummaryDto();
                    summary.setId(row.get("id", Integer.class));
                    summary.setTargetId(row.get("target_id", Integer.class));
                    summary.setType(row.get("type", String.class));
                    summary.setContent(row.get("content", String.class));
                    return summary;
                }).one();
    }

    @Override
    public String formatContent(String text, SummaryOperationTypeEnum operationType) {
        return switch (operationType) {
            case FORMAT_SUMMARY -> formatSummary(text);
            case FORMAT_SERIAL_NO -> formatSerialNo(text);
            case REMOVE_TIME -> removeTime(text);
            case REMOVE_SUB -> removeSub(text);
        };
    }

    private String formatSummary(String text) {
        if (StrUtil.isEmpty(StrUtil.trim(text))) {
            return StrUtil.EMPTY;
        }
        String[] lines = text.split("\r?\n\r?\n");
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String part = lines[i];
            if (StrUtil.isEmpty(StrUtil.trim(part))) {
                continue;
            }
            // 将第一个换行符前面和后面的信息分开

            String[] split = part.split("\r?\n", 2);
            String workName = FormatUtil.removeTime(split[0]);
            String workContent = FormatUtil.formatSummary(FormatUtil.removeSerialNo((split[1])));
            result.append(workName).append(workContent);
            if (i != lines.length - 1) {
                result.append(System.lineSeparator()).append(System.lineSeparator());
            }
        }
        return result.toString();
    }

    private String formatSerialNo(String text) {
        if (StrUtil.isEmpty(StrUtil.trim(text))) {
            return StrUtil.EMPTY;
        }
        String[] lines = text.split("\r?\n\r?\n");
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String part = lines[i];
            if (StrUtil.isEmpty(StrUtil.trim(part))) {
                continue;
            }
            // 将第一个换行符前面和后面的信息分开

            String[] split = part.split("\r?\n", 2);
            String workName = split[0];
            String workContent = FormatUtil.formatSerialNo(FormatUtil.removeSerialNo(split[1]));
            result.append(workName).append(System.lineSeparator()).append(workContent);
            if (i != lines.length - 1) {
                result.append(System.lineSeparator()).append(System.lineSeparator());
            }
        }
        return result.toString();
    }

    private String removeTime(String text) {
        return FormatUtil.removeTime(text);
    }

    private String removeSub(String text) {
        return FormatUtil.removeSub(text, 2);
    }
}
