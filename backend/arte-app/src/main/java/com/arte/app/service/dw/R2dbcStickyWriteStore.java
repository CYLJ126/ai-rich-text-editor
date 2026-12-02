package com.arte.app.service.dw;

import com.arte.app.pojo.dw.StickyDto;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.LocalDate;

/**
 * 在调用方的写事务中创建便笺，按当前账号和主键修改本人便笺。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:29 ✾
 */
final class R2dbcStickyWriteStore {
    private final DatabaseClient database;

    R2dbcStickyWriteStore(DatabaseClient database) {
        this.database = database;
    }

    /** 使用数据库生成主键，并将当前账号写入创建人与更新人。 */
    Mono<Integer> insert(String owner, StickyDto sticky, LocalDate date) {
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        INSERT INTO arte_dw_sticky (title, order_id, fold_flag, show_type, status, width, height,
                                                     content, theme_color, start_date, end_date, create_by, update_by)
                        VALUES (:title, :order, '1', 'text', '1', :width, :height, :content, :theme, :date, :date, :owner, :owner)
                        """).bind("title", sticky.getTitle()).bind("date", date).bind("owner", owner);
        query = bindNullable(query, "order", sticky.getOrderId(), Integer.class);
        query = bindNullable(query, "width", sticky.getWidth(), Integer.class);
        query = bindNullable(query, "height", sticky.getHeight(), Integer.class);
        query = bindNullable(query, "content", sticky.getContent(), String.class);
        query = bindNullable(query, "theme", sticky.getThemeColor(), String.class);
        return query.filter(statement -> statement.returnGeneratedValues("id")).mapValue(Integer.class).one();
    }

    /** 更新标题、正文和结束日期。 */
    Mono<Long> updateContent(String owner, Integer id, String title, String content, LocalDate endDate) {
        DatabaseClient.GenericExecuteSpec query = update(owner, id, "title = :title, content = :content, end_date = :date");
        query = bindNullable(query, "title", title, String.class);
        query = bindNullable(query, "content", content, String.class);
        return bindNullable(query, "date", endDate, LocalDate.class).fetch().rowsUpdated();
    }

    /** 更新便笺的宽度和高度。 */
    Mono<Long> resize(String owner, Integer id, Integer width, Integer height) {
        DatabaseClient.GenericExecuteSpec query = update(owner, id, "width = :width, height = :height");
        query = bindNullable(query, "width", width, Integer.class);
        return bindNullable(query, "height", height, Integer.class).fetch().rowsUpdated();
    }

    /** 更新便笺排序值。 */
    Mono<Long> reorder(String owner, Integer id, Integer orderId) {
        return bindNullable(update(owner, id, "order_id = :order"), "order", orderId, Integer.class).fetch().rowsUpdated();
    }

    /** 保存便笺折叠标记。 */
    Mono<Long> setFold(String owner, Integer id, String foldFlag) {
        return bindNullable(update(owner, id, "fold_flag = :fold"), "fold", foldFlag, String.class).fetch().rowsUpdated();
    }

    /** 保存便笺主题色。 */
    Mono<Long> setThemeColor(String owner, Integer id, String themeColor) {
        return bindNullable(update(owner, id, "theme_color = :theme"), "theme", themeColor, String.class).fetch().rowsUpdated();
    }

    /** 将本人便笺标为关闭。 */
    Mono<Long> close(String owner, Integer id) {
        return update(owner, id, "status = '3'").fetch().rowsUpdated();
    }

    /** 使用固定的账号条件并更新审计字段，赋值表达式由各写入口提供。 */
    private DatabaseClient.GenericExecuteSpec update(String owner, Integer id, String assignments) {
        return database.sql("UPDATE arte_dw_sticky sticky SET " + assignments
                        + ", update_by = :owner, update_time = CURRENT_TIMESTAMP WHERE"
                        + " BINARY sticky.create_by = BINARY :owner AND sticky.id = :id")
                .bind("owner", owner).bind("id", id);
    }

    /** 使用列对应的类型绑定可空参数。 */
    private static <T> DatabaseClient.GenericExecuteSpec bindNullable(DatabaseClient.GenericExecuteSpec query, String name,
                                                                     T value, Class<T> type) {
        return value == null ? query.bindNull(name, type) : query.bind(name, value);
    }
}
