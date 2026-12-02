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
    private static final String OWNER = " BINARY sticky.create_by = BINARY :owner";

    private final DatabaseClient databaseClient;
    private final PublicTransactionRunner transactions;
    private final R2dbcStickyReadStore stickyReads;

    public StickyServiceImpl(DatabaseClient databaseClient, PublicTransactionRunner transactions) {
        this.databaseClient = databaseClient;
        this.transactions = transactions;
        this.stickyReads = new R2dbcStickyReadStore(databaseClient);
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
        return transactions.required(() -> {
            LocalDate today = LocalDate.now();
            DatabaseClient.GenericExecuteSpec insert = databaseClient.sql("""
                            INSERT INTO arte_dw_sticky (title, order_id, fold_flag, show_type, status, width, height,
                                                         content, theme_color, start_date, end_date, create_by, update_by)
                            VALUES (:title, :order, '1', 'text', '1', :width, :height, :content, :theme, :date, :date, :owner, :owner)
                            """).bind("title", param.getTitle()).bind("date", today).bind("owner", owner);
            insert = bindNullable(insert, "order", param.getOrderId(), Integer.class);
            insert = bindNullable(insert, "width", param.getWidth(), Integer.class);
            insert = bindNullable(insert, "height", param.getHeight(), Integer.class);
            insert = bindNullable(insert, "content", param.getContent(), String.class);
            insert = bindNullable(insert, "theme", param.getThemeColor(), String.class);
            return insert.filter(statement -> statement.returnGeneratedValues("id"))
                    .mapValue(Integer.class).one()
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("Sticky id was not generated")))
                    .flatMap(id -> stickyReads.findOwned(owner, id));
        });
    }

    @Override
    public Mono<Boolean> updateSticky(String owner, StickyDto param) {
        DatabaseClient.GenericExecuteSpec query = update(owner, param, "title = :title, content = :content, end_date = :date");
        query = bindNullable(query, "title", param.getTitle(), String.class);
        query = bindNullable(query, "content", param.getContent(), String.class);
        return written(bindNullable(query, "date", param.getEndDate(), LocalDate.class));
    }

    @Override
    public Mono<Boolean> resizeSticky(String owner, StickyDto param) {
        DatabaseClient.GenericExecuteSpec query = update(owner, param, "width = :width, height = :height");
        query = bindNullable(query, "width", param.getWidth(), Integer.class);
        return written(bindNullable(query, "height", param.getHeight(), Integer.class));
    }

    @Override
    public Mono<Boolean> orderSticky(String owner, StickyDto param) {
        return written(bindNullable(update(owner, param, "order_id = :order"), "order", param.getOrderId(), Integer.class));
    }

    @Override
    public Mono<Boolean> foldSticky(String owner, StickyDto param) {
        String fold = param.getFoldFlag() == null ? null : param.getFoldFlag().getValue().toString();
        return written(bindNullable(update(owner, param, "fold_flag = :fold"), "fold", fold, String.class));
    }

    @Override
    public Mono<Boolean> switchThemeColor(String owner, StickyDto param) {
        return written(bindNullable(update(owner, param, "theme_color = :theme"), "theme",
                StrUtil.removePrefix(param.getThemeColor(), "#"), String.class));
    }

    @Override
    public Mono<Boolean> deleteSticky(String owner, StickyDto param) {
        return written(update(owner, param, "status = '3'"));
    }

    private DatabaseClient.GenericExecuteSpec update(String owner, StickyDto param, String assignments) {
        return databaseClient.sql("UPDATE arte_dw_sticky sticky SET " + assignments
                        + ", update_by = :owner, update_time = CURRENT_TIMESTAMP WHERE" + OWNER + " AND sticky.id = :id")
                .bind("owner", owner).bind("id", param.getId());
    }

    private Mono<Boolean> written(DatabaseClient.GenericExecuteSpec update) {
        return transactions.required(() -> update.fetch().rowsUpdated().map(rows -> rows == 1));
    }

    private <T> DatabaseClient.GenericExecuteSpec bindNullable(DatabaseClient.GenericExecuteSpec query, String name,
                                                              T value, Class<T> type) {
        return value == null ? query.bindNull(name, type) : query.bind(name, value);
    }
}
