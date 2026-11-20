package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.conversation.ConversationList;
import com.arte.ainew.pojo.conversation.ConversationList.Cursor;
import com.arte.ainew.pojo.conversation.ConversationList.Item;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 以 R2DBC 读取会话列表元数据、置顶分区和修改命令回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 05:25 ✾
 */
final class R2dbcConversationMetadataStore {
    private static final String COLUMNS = """
            SELECT conversation_id, title, metadata_version, pinned, title_manually_edited, auto_title_resolved,
                preview_text, user_message_count, last_message_micros, sort_micros, created_micros, statistics_ready
            """;
    private static final String ACTIVE = " FROM arte_ai_conversation_metadata WHERE owner_key = :owner AND active = TRUE";
    private static final String SECTION = ACTIVE + " AND pinned = :pinned";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;

    R2dbcConversationMetadataStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
    }

    Mono<Item> find(ExecutionOwner owner, String conversation) {
        ContractChecks.id(conversation, "conversationId");
        return find(ownerKey(owner), conversation);
    }

    private Mono<Item> find(String owner, String conversation) {
        return database.sql(COLUMNS + ACTIVE + " AND id_key = :id").bind("owner", owner).bind("id", key(conversation))
                .map((row, metadata) -> item(row)).one();
    }

    Mono<ConversationList.Page> list(ExecutionOwner owner, ConversationList.Query query) {
        String qualifier = ownerKey(owner);
        return transactions.readOnly(() -> {
            var cursor = query.cursor() == null ? null : Cursor.decode(query.cursor(), qualifier, query.pinned());
            return page(qualifier, query.pinned(), query.size(), cursor, false, query.includeTotal());
        });
    }

    Mono<ConversationList.Window> window(ExecutionOwner owner, ConversationList.WindowQuery query) {
        String qualifier = ownerKey(owner);
        return transactions.readOnly(() -> page(qualifier, true, 7, null, false, true).flatMap(pinned -> {
            String requested = query.anchorConversationId();
            var anchor = requested == null ? Mono.<Item>empty() : find(qualifier, requested).filter(item -> !item.pinned());
            return anchor.singleOptional().flatMap(position -> {
                var cursor = position.map(item -> cursor(qualifier, item)).orElse(null);
                return page(qualifier, false, Math.min(query.normalSize(), 100 - pinned.records().size()), cursor, true, true)
                        .map(normal -> new ConversationList.Window(pinned, normal, position.map(Item::conversationId).orElse(null),
                                requested != null && position.isEmpty()));
            });
        }));
    }

    private Mono<ConversationList.Page> page(String owner, boolean pinned, int size, Cursor cursor, boolean inclusive, boolean total) {
        String position = cursor == null ? "" : """
                 AND (sort_micros < :activity OR (sort_micros = :activity AND conversation_id %s :anchor))
                """.formatted(inclusive ? "<=" : "<");
        var base = database.sql(COLUMNS + SECTION + " " + position + " ORDER BY sort_micros DESC, conversation_id DESC LIMIT :limit")
                .bind("owner", owner).bind("pinned", pinned).bind("limit", size + 1);
        var rows = cursor == null ? base : base.bind("activity", cursor.sortMicros()).bind("anchor", cursor.conversationId());
        var count = total ? database.sql("SELECT COUNT(*)" + SECTION).bind("owner", owner).bind("pinned", pinned).mapValue(Long.class).one()
                : Mono.<Long>empty();
        return rows.map((row, metadata) -> item(row)).all().collectList().flatMap(items -> {
            boolean more = items.size() > size;
            var retained = more ? items.subList(0, size) : items;
            String next = more ? cursor(owner, retained.getLast()).encode() : null;
            return count.singleOptional().map(value -> new ConversationList.Page(retained, next, more, value.orElse(null)));
        });
    }

    Mono<ConversationList.CommandResult> receipt(ExecutionOwner owner, String command) {
        ContractChecks.id(command, "commandId");
        return database.sql("""
                SELECT workspace_snapshot FROM arte_ai_conversation_metadata_command
                WHERE owner_key = :owner AND command_key = :id
                """).bind("owner", ownerKey(owner)).bind("id", key(command)).mapValue(String.class).one()
                .map(payload -> codec.decode(payload, ConversationList.CommandResult.class));
    }

    private static Cursor cursor(String owner, Item item) {
        var at = item.sortActivityAt();
        long micros = Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000), at.getNano() / 1_000);
        return new Cursor(1, owner, item.pinned(), micros, item.conversationId());
    }

    private static Item item(Row row) {
        return new Item(row.get("conversation_id", String.class), row.get("title", String.class), row.get("metadata_version", Long.class),
                Boolean.TRUE.equals(row.get("pinned", Boolean.class)), Boolean.TRUE.equals(row.get("title_manually_edited", Boolean.class)),
                Boolean.TRUE.equals(row.get("auto_title_resolved", Boolean.class)), row.get("preview_text", String.class),
                row.get("user_message_count", Long.class), instant(row.get("last_message_micros", Long.class)),
                instant(row.get("sort_micros", Long.class)), instant(row.get("created_micros", Long.class)),
                Boolean.TRUE.equals(row.get("statistics_ready", Boolean.class)));
    }

    private static Instant instant(Long micros) {
        return micros == null ? null : Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000), Math.floorMod(micros, 1_000_000) * 1_000);
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
