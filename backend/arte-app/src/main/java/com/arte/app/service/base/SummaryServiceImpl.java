package com.arte.app.service.base;

import cn.hutool.core.util.StrUtil;
import com.arte.app.api.base.SummaryService;
import com.arte.app.common.enums.SummaryOperationTypeEnum;
import com.arte.app.pojo.base.SummaryDto;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.FormatUtil;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * @author zhangsc
 * @since 2025/9/27 14:39
 */
@Service
public class SummaryServiceImpl implements SummaryService {

    private final PublicTransactionRunner transactions;
    private final R2dbcSummaryReadStore summaryReads;
    private final R2dbcSummaryWriteStore summaryWrites;

    public SummaryServiceImpl(DatabaseClient databaseClient, PublicTransactionRunner transactions) {
        this.transactions = transactions;
        this.summaryReads = new R2dbcSummaryReadStore(databaseClient);
        this.summaryWrites = new R2dbcSummaryWriteStore(databaseClient);
    }

    @Override
    public Mono<Boolean> saveSummary(SummaryDto summary) {
        int targetId = summary.getTargetId();
        String type = summary.getType();
        Integer requestedId = summary.getId();
        String content = summary.getContent();
        return transactions.required(() -> summaryWrites.findIdForUpdate(targetId, type, requestedId)
                .flatMap(id -> summaryWrites.updateContent(id, StrUtil.nullToEmpty(content)))
                .switchIfEmpty(Mono.defer(() -> {
                    if (content == null) {
                        return Mono.error(new IllegalArgumentException("error.field.summaryContentRequired"));
                    }
                    return summaryWrites.insert(targetId, type, requestedId, content);
                }))
                .map(rows -> rows == 1));
    }

    @Override
    public Mono<SummaryDto> getSummaryByTargetIdAndType(Integer targetId, String type) {
        return summaryReads.findByTargetAndType(targetId, type);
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
