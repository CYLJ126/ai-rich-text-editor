package com.arte.app.service.dw;

import cn.hutool.core.util.StrUtil;
import com.arte.app.api.dw.StickyService;
import com.arte.app.common.enums.DwStickyShowTypeEnum;
import com.arte.app.pojo.dw.StickyDto;
import com.arte.app.pojo.dw.param.StickyParam;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.YesOrNoEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 个人便笺查询和写入
 *
 * @author zhangsc
 * @since 2025-06-20
 */
@Service
public class StickyServiceImpl implements StickyService {
    private static final String COLUMNS = """
            sticky.id, sticky.title, sticky.order_id, sticky.fold_flag, sticky.show_type, sticky.status, sticky.width,
            sticky.height, sticky.content, sticky.theme_color, sticky.start_date, sticky.end_date, sticky.create_by,
            sticky.update_by, sticky.create_time, sticky.update_time
            """;
    private static final String OWNER = " BINARY sticky.create_by = BINARY :owner";
    private static final Set<String> SORT_COLUMNS = Set.of("id", "title", "order_id", "fold_flag", "show_type", "status",
            "width", "height", "content", "theme_color", "start_date", "end_date", "create_by", "update_by", "create_time", "update_time");

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner transactions;

    @Override
    public Mono<PageView<StickyDto>> listStickies(String owner, StickyParam param, Locale locale) {
        return transactions.readOnly(() -> {
            long current = param.getCurrent();
            long size = param.getSize();
            boolean countEnabled = size >= 0 && param.searchCount();
            long offset = size > 0 ? Math.multiplyExact(Math.max(current - 1, 0), size) : 0;
            var count = countEnabled ? filtered("COUNT(*)", owner, param, "").mapValue(Long.class).one() : Mono.just(0L);
            return count.flatMap(total -> {
                var page = new PageView<StickyDto>(locale);
                page.setCurrent(current).setSize(size).setTotal(total);
                if ((countEnabled && total <= offset) || size == 0) return Mono.just(page);
                String sort = orderBy(param);
                var rows = filtered(COLUMNS, owner, param, sort + (size >= 0 ? " LIMIT :size OFFSET :offset" : ""));
                if (size >= 0) rows = rows.bind("size", size).bind("offset", offset);
                return rows.map((row, metadata) -> sticky(row)).all().collectList().map(records -> {
                    page.setRecords(records);
                    return page;
                });
            });
        });
    }

    private String orderBy(StickyParam param) {
        String specified = param.orders().stream().map(order -> {
            String column = order.getColumn().toLowerCase(Locale.ROOT);
            if (!SORT_COLUMNS.contains(column)) throw new IllegalArgumentException("Unsupported sticky sort column");
            return "sticky." + column + (order.isAsc() ? " ASC" : " DESC");
        }).collect(Collectors.joining(", "));
        return specified.isEmpty() ? " ORDER BY sticky.id" : " ORDER BY " + specified + ", sticky.id";
    }

    private DatabaseClient.GenericExecuteSpec filtered(String projection, String owner, StickyParam param, String suffix) {
        StringBuilder sql = new StringBuilder("SELECT ").append(projection)
                .append(" FROM arte_dw_sticky sticky WHERE").append(OWNER).append(" AND sticky.status <> '3'");
        if (param.getId() != null) sql.append(" AND sticky.id = :id");
        if (param.getTitle() != null) sql.append(" AND sticky.title LIKE CONCAT('%', :title, '%')");
        if (param.getContent() != null) sql.append(" AND sticky.content LIKE CONCAT('%', :content, '%')");
        if (param.getEndDate() != null) sql.append(" AND sticky.end_date >= :endDate");
        boolean tagFilter = param.getTags() != null && !param.getTags().isEmpty();
        if (tagFilter) {
            sql.append("""
                     AND EXISTS (
                         SELECT 1 FROM arte_base_tag_relation relation JOIN arte_base_tag tag ON tag.id = relation.tag_id
                         WHERE relation.source_id = sticky.id AND relation.tag_type = 'sticky'
                           AND BINARY tag.create_by = BINARY :owner AND relation.tag_id IN (:tags)
                     )
                    """);
        }
        var query = databaseClient.sql(sql.append(suffix).toString()).bind("owner", owner);
        if (param.getId() != null) query = query.bind("id", param.getId());
        if (param.getTitle() != null) query = query.bind("title", param.getTitle());
        if (param.getContent() != null) query = query.bind("content", param.getContent());
        if (param.getEndDate() != null) query = query.bind("endDate", param.getEndDate());
        if (tagFilter) query = query.bind("tags", param.getTags());
        return query;
    }

    @Override
    public Mono<StickyDto> getStickyById(String owner, int id) {
        return transactions.readOnly(() -> databaseClient.sql("SELECT " + COLUMNS
                                + " FROM arte_dw_sticky sticky WHERE" + OWNER + " AND sticky.id = :id")
                .bind("owner", owner).bind("id", id).map((row, metadata) -> sticky(row)).one()
                .flatMap(sticky -> databaseClient.sql("""
                                SELECT relation.tag_id FROM arte_base_tag_relation relation
                                JOIN arte_base_tag tag ON tag.id = relation.tag_id
                                WHERE relation.source_id = :id AND relation.tag_type = 'sticky'
                                  AND BINARY tag.create_by = BINARY :owner ORDER BY relation.id
                                """).bind("owner", owner).bind("id", id).mapValue(Integer.class).all().collectList()
                        .map(tags -> tags.isEmpty() ? sticky : sticky.setTags(tags))));
    }

    @Override
    public Mono<StickyDto> addSticky(String owner, StickyDto param) {
        return transactions.required(() -> {
            LocalDate today = LocalDate.now();
            var insert = databaseClient.sql("""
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
                    .flatMap(id -> databaseClient.sql("SELECT " + COLUMNS
                                        + " FROM arte_dw_sticky sticky WHERE" + OWNER + " AND sticky.id = :id")
                            .bind("owner", owner).bind("id", id).map((row, metadata) -> sticky(row)).one());
        });
    }

    @Override
    public Mono<Boolean> updateSticky(String owner, StickyDto param) {
        var query = update(owner, param, "title = :title, content = :content, end_date = :date");
        query = bindNullable(query, "title", param.getTitle(), String.class);
        query = bindNullable(query, "content", param.getContent(), String.class);
        return written(bindNullable(query, "date", param.getEndDate(), LocalDate.class));
    }

    @Override
    public Mono<Boolean> resizeSticky(String owner, StickyDto param) {
        var query = update(owner, param, "width = :width, height = :height");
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

    private StickyDto sticky(Row row) {
        var sticky = new StickyDto();
        sticky.setId(row.get("id", Integer.class)).setTitle(row.get("title", String.class))
                .setOrderId(row.get("order_id", Integer.class)).setWidth(row.get("width", Integer.class))
                .setHeight(row.get("height", Integer.class)).setContent(row.get("content", String.class))
                .setThemeColor(row.get("theme_color", String.class)).setStartDate(row.get("start_date", LocalDate.class))
                .setEndDate(row.get("end_date", LocalDate.class));
        sticky.setFoldFlag(YesOrNoEnum.fromValue(Integer.parseInt(row.get("fold_flag", String.class))));
        sticky.setStatus(StatusEnum.fromValue(Integer.parseInt(row.get("status", String.class))));
        String show = row.get("show_type", String.class);
        sticky.setShowType(Arrays.stream(DwStickyShowTypeEnum.values()).filter(type -> type.getValue().equals(show))
                .findFirst().orElse(null));
        sticky.setCreateBy(row.get("create_by", String.class));
        sticky.setUpdateBy(row.get("update_by", String.class));
        sticky.setCreateTime(row.get("create_time", LocalDateTime.class));
        sticky.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return sticky;
    }
}
