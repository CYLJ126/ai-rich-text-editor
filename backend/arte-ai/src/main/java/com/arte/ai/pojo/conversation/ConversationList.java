package com.arte.ai.pojo.conversation;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.serialization.CanonicalJson;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * 新目录契约，与旧 offset 分页和执行版本独立。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/15 09:28 ✾
 */
public final class ConversationList {

    private ConversationList() {
    }

    public record Item(String conversationId, String title, long metadataVersion, boolean pinned,
                       boolean titleManuallyEdited, boolean autoTitleResolved, String previewText,
                       Long userMessageCount, Instant lastMessageGeneratedAt, Instant sortActivityAt,
                       Instant createdAt, boolean statisticsReady,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       String executionState) {
        public Item(String conversationId, String title, long metadataVersion, boolean pinned, boolean titleManuallyEdited,
                    boolean autoTitleResolved, String previewText, Long userMessageCount, Instant lastMessageGeneratedAt,
                    Instant sortActivityAt, Instant createdAt, boolean statisticsReady) {
            this(conversationId, title, metadataVersion, pinned, titleManuallyEdited, autoTitleResolved, previewText,
                    userMessageCount, lastMessageGeneratedAt, sortActivityAt, createdAt, statisticsReady, null);
        }
    }

    public record Page(List<Item> records, String nextCursor, boolean hasMore, Long total) {
        public Page {
            records = List.copyOf(records);
        }
    }

    public record Window(Page pinned, Page normal, String anchorConversationId, boolean anchorFallback) {
    }

    public record Query(boolean pinned, int size, String cursor,
                        @JsonSetter(nulls = Nulls.AS_EMPTY) boolean includeTotal) {
        public Query {
            ContractChecks.range(size, "size", 1, 20);
            if (cursor != null) ContractChecks.text(cursor, "cursor", 2048);
        }
    }

    public record WindowQuery(int normalSize, String anchorConversationId) {
        public WindowQuery {
            ContractChecks.range(normalSize, "normalSize", 1, 100);
            ContractChecks.optionalId(anchorConversationId, "anchorConversationId");
        }
    }

    /**
     * 通用会话目录的归属和置顶分区游标，保留版本 1 的序列化格式。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 05:25 ✾
     */
    public record Cursor(int version, String owner, boolean pinned, long sortMicros, String conversationId) {
        private static final JsonMapper JSON = JsonMapper.builder().build();

        public static Cursor decode(String cursor, String owner, boolean pinned) {
            try {
                var value = JSON.readValue(Base64.getUrlDecoder().decode(cursor), Cursor.class);
                ContractChecks.id(value.conversationId(), "cursor conversationId");
                ContractChecks.require(value.version() == 1 && value.owner().equals(owner) && value.pinned() == pinned,
                        "Cursor scope or filter mismatch");
                return value;
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid conversation cursor", invalid);
            }
        }

        public String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(this));
        }
    }

    /**
     * rename 与 setPinned 共用命令键空间；只允许二者之一。
     */
    public record Command(String conversationId, long expectedMetadataVersion, String title, Boolean pinned,
                          String idempotencyKey) {
        public Command {
            ContractChecks.id(conversationId, "conversationId");
            ContractChecks.range(expectedMetadataVersion, "expectedMetadataVersion", 0, Long.MAX_VALUE);
            ContractChecks.id(idempotencyKey, "idempotencyKey");
            ContractChecks.require((title != null) != (pinned != null), "Exactly one metadata operation is required");
            if (title != null) {
                title = title.strip();
                ContractChecks.text(title, "title", 256);
            }
        }

        public String digest() {
            return CanonicalJson.digest(List.of(conversationId, expectedMetadataVersion,
                    title == null ? "setPinned" : "rename", title == null ? pinned.toString() : title));
        }
    }

    /**
     * 重放返回首次提交的回执；不把当前值伪装成原结果。
     */
    public record Receipt(String conversationId, String commandId, Item conversation, long pinnedCount,
                          boolean changed) {
    }

    public record CommandResult(String commandId, com.arte.ai.pojo.execution.StoreOutcome.Code outcome,
                                Receipt receipt) {
    }
}
