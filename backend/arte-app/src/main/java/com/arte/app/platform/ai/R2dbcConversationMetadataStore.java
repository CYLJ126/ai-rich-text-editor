package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.conversation.ConversationList;
import com.arte.ainew.pojo.conversation.ConversationList.Cursor;
import com.arte.ainew.pojo.conversation.ConversationList.Item;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.APPLIED;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.IDEMPOTENCY_CONFLICT;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.PIN_LIMIT_REACHED;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.VERSION_CONFLICT;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 会话列表元数据、置顶配额及修改命令回执的 R2DBC 存储。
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
    private final R2dbcExecutionOutboxStore locks;
    private final R2dbcBudgetSettlementService execution;

    R2dbcConversationMetadataStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                    R2dbcExecutionOutboxStore locks, R2dbcBudgetSettlementService execution) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.locks = locks;
        this.execution = execution;
    }

    Mono<Item> find(ExecutionOwner owner, String conversation) {
        ContractChecks.id(conversation, "conversationId");
        return find(ownerKey(owner), conversation, false);
    }

    private Mono<Item> find(String owner, String conversation, boolean current) {
        return database.sql(COLUMNS + ACTIVE + " AND id_key = :id" + (current ? " FOR UPDATE" : ""))
                .bind("owner", owner).bind("id", key(conversation))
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
            var anchor = requested == null ? Mono.<Item>empty() : find(qualifier, requested, false).filter(item -> !item.pinned());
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
        return storedReceipt(ownerKey(owner), key(command), false).map(StoredReceipt::result);
    }

    Mono<StoreOutcome<ConversationList.Receipt>> change(ExecutionOwner owner, ConversationList.Command command) {
        String qualifier = ownerKey(owner);
        String id = key(command.idempotencyKey());
        String digest = command.digest();
        return transactions.required(() -> locks.lockKey(key("conversation-metadata-command", qualifier, id))
                .then(locks.lockKey(key("conversation-pins", qualifier)))
                .then(storedReceipt(qualifier, id, true)).map(stored -> {
                    if (!stored.digest().equals(digest)) return StoreOutcome.<ConversationList.Receipt>rejected(IDEMPOTENCY_CONFLICT);
                    var previous = stored.result();
                    return previous.receipt() == null ? StoreOutcome.<ConversationList.Receipt>rejected(previous.outcome()) : StoreOutcome.replayed(previous.receipt());
                }).switchIfEmpty(Mono.defer(() -> currentConversation(owner, qualifier, command.conversationId())
                        .flatMap(conversation -> find(qualifier, conversation.conversationId(), true)
                                .flatMap(current -> apply(qualifier, id, digest, conversation, command, current)))
                        .switchIfEmpty(Mono.defer(() -> reject(qualifier, id, digest, command, NOT_FOUND))))));
    }

    private Mono<StoreOutcome<ConversationList.Receipt>> apply(String owner, String id, String digest, Conversation conversation,
                                                             ConversationList.Command command, Item current) {
        if (current.metadataVersion() != command.expectedMetadataVersion()) {
            return reject(owner, id, digest, command, VERSION_CONFLICT);
        }
        return database.sql("SELECT id_key" + SECTION + " FOR UPDATE").bind("owner", owner).bind("pinned", true)
                .mapValue(String.class).all().count().flatMap(pinCount -> {
                    if (Boolean.TRUE.equals(command.pinned()) && !current.pinned() && pinCount >= 7) {
                        return reject(owner, id, digest, command, PIN_LIMIT_REACHED);
                    }
                    String title = command.title() == null ? current.title() : command.title();
                    boolean pinned = command.pinned() == null ? current.pinned() : command.pinned();
                    boolean changed = !title.equals(current.title()) || pinned != current.pinned();
                    var updated = changed ? new Item(current.conversationId(), title, Math.incrementExact(current.metadataVersion()), pinned,
                            command.title() != null || current.titleManuallyEdited(), current.autoTitleResolved(), current.previewText(),
                            current.userMessageCount(), current.lastMessageGeneratedAt(), current.sortActivityAt(), current.createdAt(), current.statisticsReady())
                            : current;
                    long count = !changed || command.pinned() == null ? pinCount : pinCount + (pinned ? 1 : -1);
                    var receipt = new ConversationList.Receipt(command.conversationId(), command.idempotencyKey(), updated, count, changed);
                    var saved = changed ? saveMetadata(owner, current, updated) : Mono.<Void>empty();
                    return saved.then(Mono.defer(() -> changed && command.title() != null ? saveTitle(owner, conversation, title) : Mono.empty()))
                            .then(Mono.defer(() -> saveReceipt(owner, id, digest, new ConversationList.CommandResult(command.idempotencyKey(), APPLIED, receipt))))
                            .thenReturn(StoreOutcome.applied(receipt));
                });
    }

    private Mono<Conversation> currentConversation(ExecutionOwner owner, String qualifier, String conversation) {
        return database.sql("""
                SELECT workspace_snapshot FROM arte_ai_conversation WHERE id_key = :id AND owner_key = :owner FOR UPDATE
                """).bind("id", key(conversation)).bind("owner", qualifier).mapValue(String.class).one()
                .map(payload -> codec.decode(payload, Conversation.class)).filter(record -> owner.equals(record.owner())
                        && conversation.equals(record.conversationId()) && record.state() == Conversation.State.ACTIVE);
    }

    private Mono<Void> saveMetadata(String owner, Item current, Item updated) {
        return writeOne(database.sql("""
                UPDATE arte_ai_conversation_metadata SET title = :title, metadata_version = :next, pinned = :pinned,
                    title_manually_edited = :manual
                WHERE id_key = :id AND owner_key = :owner AND active = TRUE AND metadata_version = :previous
                """).bind("id", key(current.conversationId())).bind("owner", owner).bind("previous", current.metadataVersion())
                .bind("title", updated.title()).bind("next", updated.metadataVersion()).bind("pinned", updated.pinned()).bind("manual", updated.titleManuallyEdited()));
    }

    private Mono<Void> saveTitle(String owner, Conversation conversation, String title) {
        return execution.databaseTime().flatMap(now -> {
            Instant at = now.isBefore(conversation.updatedAt()) ? conversation.updatedAt() : now;
            var renamed = new Conversation(conversation.conversationId(), conversation.owner(), title, conversation.version(), conversation.chatProfile(),
                    conversation.resources(), conversation.state(), conversation.createdAt(), at);
            return writeOne(database.sql("""
                    UPDATE arte_ai_conversation SET workspace_snapshot = :payload WHERE id_key = :id AND owner_key = :owner AND version_no = :version
                    """).bind("id", key(conversation.conversationId())).bind("owner", owner).bind("version", conversation.version())
                    .bind("payload", codec.encode(renamed)));
        });
    }

    private Mono<StoredReceipt> storedReceipt(String owner, String id, boolean current) {
        return database.sql("""
                SELECT request_digest, workspace_snapshot FROM arte_ai_conversation_metadata_command
                WHERE owner_key = :owner AND command_key = :id
                """ + (current ? " FOR UPDATE" : "")).bind("owner", owner).bind("id", id).map((row, metadata) ->
                new StoredReceipt(row.get("request_digest", String.class), codec.decode(row.get("workspace_snapshot", String.class), ConversationList.CommandResult.class))).one();
    }

    private Mono<StoreOutcome<ConversationList.Receipt>> reject(String owner, String id, String digest, ConversationList.Command command,
                                                               StoreOutcome.Code code) {
        return saveReceipt(owner, id, digest, new ConversationList.CommandResult(command.idempotencyKey(), code, null)).thenReturn(StoreOutcome.rejected(code));
    }

    private Mono<Void> saveReceipt(String owner, String id, String digest, ConversationList.CommandResult result) {
        return writeOne(database.sql("""
                INSERT INTO arte_ai_conversation_metadata_command (owner_key, command_key, request_digest, workspace_snapshot)
                VALUES (:owner, :id, :digest, :payload)
                """).bind("owner", owner).bind("id", id).bind("digest", digest).bind("payload", codec.encode(result)));
    }

    /**
     * 已存命令的请求摘要和原始结果，包含成功或拒绝。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 05:37 ✾
     */
    private record StoredReceipt(String digest, ConversationList.CommandResult result) {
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
