package com.arte.app.service.dw;

import com.arte.app.common.enums.DwStickyShowTypeEnum;
import com.arte.app.pojo.dw.StickyDto;
import com.arte.app.pojo.dw.param.StickyParam;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.YesOrNoEnum;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 按当前账号读取个人便笺及其标签，供调用方在事务内组合。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:17 ✾
 */
final class R2dbcStickyReadStore {
    private static final String COLUMNS = """
            sticky.id, sticky.title, sticky.order_id, sticky.fold_flag, sticky.show_type, sticky.status, sticky.width,
            sticky.height, sticky.content, sticky.theme_color, sticky.start_date, sticky.end_date, sticky.create_by,
            sticky.update_by, sticky.create_time, sticky.update_time
            """;
    private static final String OWNER = " BINARY sticky.create_by = BINARY :owner";
    private static final Set<String> SORT_COLUMNS = Set.of("id", "title", "order_id", "fold_flag", "show_type", "status",
            "width", "height", "content", "theme_color", "start_date", "end_date", "create_by", "update_by", "create_time", "update_time");

    private final DatabaseClient database;

    R2dbcStickyReadStore(DatabaseClient database) {
        this.database = database;
    }

    /** 按列表条件统计当前账号的未关闭便笺。 */
    Mono<Long> count(String owner, StickyParam param) {
        return filtered("COUNT(*)", owner, param, "").mapValue(Long.class).one();
    }

    /** 按列表条件读取便笺，使用白名单排序并以主键稳定同值顺序。 */
    Flux<StickyDto> list(String owner, StickyParam param, long size, long offset) {
        String order = orderBy(param);
        DatabaseClient.GenericExecuteSpec query = filtered(COLUMNS, owner, param,
                order + (size >= 0 ? " LIMIT :size OFFSET :offset" : ""));
        if (size >= 0) {
            query = query.bind("size", size).bind("offset", offset);
        }
        return query.map((row, metadata) -> sticky(row)).all();
    }

    /** 根据账号和主键查便笺，详情与创建回读共用投影。 */
    Mono<StickyDto> findOwned(String owner, int id) {
        return database.sql("SELECT " + COLUMNS + " FROM arte_dw_sticky sticky WHERE" + OWNER + " AND sticky.id = :id")
                .bind("owner", owner).bind("id", id).map((row, metadata) -> sticky(row)).one();
    }

    /** 为已查到的便笺按绑定顺序读取当前账号的便笺标签。 */
    Flux<Integer> findTags(String owner, int id) {
        return database.sql("""
                        SELECT relation.tag_id FROM arte_base_tag_relation relation
                        JOIN arte_base_tag tag ON tag.id = relation.tag_id
                        WHERE relation.source_id = :id AND relation.tag_type = 'sticky'
                          AND BINARY tag.create_by = BINARY :owner ORDER BY relation.id
                        """).bind("owner", owner).bind("id", id).mapValue(Integer.class).all();
    }

    private static String orderBy(StickyParam param) {
        String specified = param.orders().stream().map(order -> {
            String column = order.column().toLowerCase(Locale.ROOT);
            if (!SORT_COLUMNS.contains(column)) {
                throw new IllegalArgumentException("Unsupported sticky sort column");
            }
            return "sticky." + column + (order.asc() ? " ASC" : " DESC");
        }).collect(Collectors.joining(", "));
        return specified.isEmpty() ? " ORDER BY sticky.id" : " ORDER BY " + specified + ", sticky.id";
    }

    private DatabaseClient.GenericExecuteSpec filtered(String projection, String owner, StickyParam param, String suffix) {
        StringBuilder sql = new StringBuilder("SELECT ").append(projection)
                .append(" FROM arte_dw_sticky sticky WHERE").append(OWNER).append(" AND sticky.status <> '3'");
        if (param.getId() != null) {
            sql.append(" AND sticky.id = :id");
        }
        if (param.getTitle() != null) {
            sql.append(" AND sticky.title LIKE CONCAT('%', :title, '%')");
        }
        if (param.getContent() != null) {
            sql.append(" AND sticky.content LIKE CONCAT('%', :content, '%')");
        }
        if (param.getEndDate() != null) {
            sql.append(" AND sticky.end_date >= :endDate");
        }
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
        DatabaseClient.GenericExecuteSpec query = database.sql(sql.append(suffix).toString()).bind("owner", owner);
        if (param.getId() != null) {
            query = query.bind("id", param.getId());
        }
        if (param.getTitle() != null) {
            query = query.bind("title", param.getTitle());
        }
        if (param.getContent() != null) {
            query = query.bind("content", param.getContent());
        }
        if (param.getEndDate() != null) {
            query = query.bind("endDate", param.getEndDate());
        }
        if (tagFilter) {
            query = query.bind("tags", param.getTags());
        }
        return query;
    }

    private static StickyDto sticky(Row row) {
        StickyDto sticky = new StickyDto();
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
