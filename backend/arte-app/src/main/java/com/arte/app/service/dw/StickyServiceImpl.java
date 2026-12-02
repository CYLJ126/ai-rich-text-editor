package com.arte.app.service.dw;

import cn.hutool.core.util.StrUtil;
import com.arte.app.api.dw.StickyService;
import com.arte.app.pojo.dw.StickyDto;
import com.arte.app.pojo.dw.param.StickyParam;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * 个人便笺查询和写入
 *
 * @author zhangsc
 * @since 2025-06-20
 */
@Service
public class StickyServiceImpl implements StickyService {
    private final PublicTransactionRunner transactions;
    private final R2dbcStickyReadStore stickyReads;
    private final R2dbcStickyWriteStore stickyWrites;

    public StickyServiceImpl(DatabaseClient databaseClient, PublicTransactionRunner transactions) {
        this.transactions = transactions;
        this.stickyReads = new R2dbcStickyReadStore(databaseClient);
        this.stickyWrites = new R2dbcStickyWriteStore(databaseClient);
    }

    @Override
    public Mono<PageView<StickyDto>> listStickies(String owner, StickyParam param, Locale locale) {
        return transactions.readOnly(() -> {
            long current = param.getCurrent();
            long size = param.getSize();
            boolean countEnabled = size >= 0 && param.searchCount();
            long offset = size > 0 ? Math.multiplyExact(Math.max(current - 1, 0), size) : 0;
            Mono<Long> count = countEnabled ? stickyReads.count(owner, param) : Mono.just(0L);
            return count.flatMap(total -> {
                if ((countEnabled && total <= offset) || size == 0) {
                    return Mono.just(PageView.success(current, size, total, List.of(), locale));
                }
                return stickyReads.list(owner, param, size, offset).collectList()
                        .map(records -> PageView.success(current, size, total, records, locale));
            });
        });
    }

    @Override
    public Mono<StickyDto> getStickyById(String owner, int id) {
        return transactions.readOnly(() -> stickyReads.findOwned(owner, id)
                .flatMap(sticky -> stickyReads.findTags(owner, id).collectList()
                        .map(tags -> tags.isEmpty() ? sticky : sticky.setTags(tags))));
    }

    @Override
    public Mono<StickyDto> addSticky(String owner, StickyDto param) {
        return transactions.required(() -> stickyWrites.insert(owner, param, LocalDate.now())
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Sticky id was not generated")))
                .flatMap(id -> stickyReads.findOwned(owner, id)));
    }

    @Override
    public Mono<Boolean> updateSticky(String owner, StickyDto param) {
        return written(stickyWrites.updateContent(owner, param.getId(), param.getTitle(), param.getContent(), param.getEndDate()));
    }

    @Override
    public Mono<Boolean> resizeSticky(String owner, StickyDto param) {
        return written(stickyWrites.resize(owner, param.getId(), param.getWidth(), param.getHeight()));
    }

    @Override
    public Mono<Boolean> orderSticky(String owner, StickyDto param) {
        return written(stickyWrites.reorder(owner, param.getId(), param.getOrderId()));
    }

    @Override
    public Mono<Boolean> foldSticky(String owner, StickyDto param) {
        String fold = param.getFoldFlag() == null ? null : param.getFoldFlag().getValue().toString();
        return written(stickyWrites.setFold(owner, param.getId(), fold));
    }

    @Override
    public Mono<Boolean> switchThemeColor(String owner, StickyDto param) {
        return written(stickyWrites.setThemeColor(owner, param.getId(), StrUtil.removePrefix(param.getThemeColor(), "#")));
    }

    @Override
    public Mono<Boolean> deleteSticky(String owner, StickyDto param) {
        return written(stickyWrites.close(owner, param.getId()));
    }

    private Mono<Boolean> written(Mono<Long> updatedRows) {
        return transactions.required(() -> updatedRows.map(rows -> rows == 1));
    }
}
