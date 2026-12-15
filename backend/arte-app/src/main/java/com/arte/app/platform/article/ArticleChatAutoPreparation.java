package com.arte.app.platform.article;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.context.ChatMaterialPreparation;
import com.arte.ai.application.entry.ArticleQuestionClassifier;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

import static com.arte.core.enums.ResultCodeEnum.*;

/** 登记与原会话绑定的判别报价、授权和持久化执行。 */
@Service
@Import(ArticleQuestionClassifier.class)
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.auto-enabled"},
        havingValue = "true")
public final class ArticleChatAutoPreparation {
    private static final Duration QUOTE_TTL = Duration.ofMinutes(3);
    private static final Duration PREPARE_TTL = Duration.ofMinutes(15);
    private static final Duration EXECUTION = Duration.ofSeconds(20);
    private final DatabaseClient db;
    private final PlatformJson json;
    private final ConversationService conversations;
    private final R2dbcArticleSourceAuthorization sources;
    private final ArticleQuestionClassifier classifier;

    public ArticleChatAutoPreparation(DatabaseClient db, PlatformJson json, ConversationService conversations,
                                      R2dbcArticleSourceAuthorization sources, ArticleQuestionClassifier classifier) {
        this.db = db;
        this.json = json;
        this.conversations = conversations;
        this.sources = sources;
        this.classifier = classifier;
    }

    public record Input(String draftKey, String draftVersion, String conversationId, String articleId, String revision,
                        String question, DefinitionRef binding, DefinitionRef capability, String budgetRef) {
        ResourceSelection article() {
            return new ResourceSelection("article", articleId, revision, null, null, null, null);
        }
    }

    public record Preview(String preparationId, ArticleQuestionClassifier.Quote quote, Instant quoteUntil, Instant prepareUntil) {
    }

    public record Status(String preparationId, String state, ArticleQuestionClassifier.Intent intent, String reason) {
    }

    private record Payload(Input input, ArticleQuestionClassifier.Quote quote) {
    }

    private record Row(String key, String inputDigest, Payload payload, Instant quoteUntil,
                       Instant prepareUntil, Instant executionUntil) {
        Preview preview() {
            return new Preview(key, payload.quote(), quoteUntil, prepareUntil);
        }
    }

    public Mono<Preview> quote(Input input, ExecutionContext context) {
        return Mono.defer(() -> {
            String key = ContentDigests.key("article-chat-auto-v1", owner(context), input.conversationId(), input.draftKey(), input.draftVersion());
            String digest = CanonicalJson.digest(input);
            var fixed = execution(key, input, context, Instant.now().plus(EXECUTION));
            return authorize(input, context).then(find(key, context)
                            .switchIfEmpty(Mono.defer(() -> classifier.quote(input.question(), input.binding(), input.capability(), fixed)
                                    .flatMap(quote -> insert(key, digest, new Payload(input, quote), context)))))
                    .map(row -> {
                        if (!digest.equals(row.inputDigest())) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
                        return row.preview();
                    });
        });
    }

    public Mono<Status> authorizeAndStart(String preparationId, String fingerprint, ExecutionContext context) {
        return required(preparationId, context).flatMap(row -> {
            if (!row.payload().quote().fingerprint().equals(fingerprint)) return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
            var input = row.payload().input();
            return authorize(input, context).then(Mono.defer(() -> {
                if (row.executionUntil() != null) return Mono.just(row);
                if (!Instant.now().isBefore(row.quoteUntil())) return Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID));
                return db.sql("""
                        UPDATE arte_article_chat_auto_preparation SET execution_until=:until
                        WHERE preparation_key=:key AND owner_digest=:owner AND execution_until IS NULL AND quote_until > UTC_TIMESTAMP(6)
                        """).bind("until", local(Instant.now().plus(EXECUTION))).bind("key", row.key()).bind("owner", owner(context))
                        .fetch().rowsUpdated().then(required(preparationId, context));
            })).flatMap(approved -> {
                var status = readExecution(approved, context);
                return status.switchIfEmpty(Mono.defer(() -> {
                    if (approved.executionUntil() == null || !Instant.now().isBefore(approved.executionUntil())) {
                        return Mono.just(new Status(approved.key(), "EXPIRED", null, null));
                    }
                    var fixed = execution(approved.key(), input, context, approved.executionUntil());
                    return classifier.submit(input.question(), input.binding(), input.capability(), approved.payload().quote(), fixed)
                            .thenReturn(new Status(approved.key(), "ACCEPTED", null, null));
                }));
            });
        });
    }

    public Mono<Status> status(String preparationId, ExecutionContext context) {
        return required(preparationId, context).flatMap(row -> authorize(row.payload().input(), context).then(readExecution(row, context))
                .defaultIfEmpty(new Status(row.key(), row.executionUntil() == null ? "QUOTED"
                        : Instant.now().isBefore(row.executionUntil()) ? "AWAITING_ACCEPTANCE" : "EXPIRED", null, null)));
    }

    Mono<ArticleQuestionClassifier.Intent> consume(ResourceSelection selection, String question, ChatMaterialPreparation prepared,
                                                    ExecutionContext context) {
        return required(selection.credential(), context).flatMap(row -> {
            var input = row.payload().input();
            if (!Instant.now().isBefore(row.prepareUntil()) || !input.conversationId().equals(prepared.conversationId())
                    || !input.articleId().equals(selection.resourceId()) || !input.revision().equals(selection.version())
                    || !input.question().equals(question) || !Objects.equals(input.binding(), prepared.binding())
                    || !Objects.equals(input.capability(), prepared.capability()) || !input.budgetRef().equals(context.budgetRef())) {
                return Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID));
            }
            return authorize(input, context).then(readExecution(row, context))
                    .filter(status -> status.intent() != null).map(Status::intent)
                    .switchIfEmpty(Mono.error(new AdmissionException(AI_RESULT_NOT_AVAILABLE)));
        });
    }

    private Mono<Status> readExecution(Row row, ExecutionContext context) {
        if (row.executionUntil() == null) return Mono.empty();
        return classifier.status(executionId(row.key()), context)
                .map(status -> new Status(row.key(), status.state(), status.intent(), status.reason()))
                .onErrorResume(AdmissionException.class, failure -> failure.getResultCode() == AI_NOT_FOUND ? Mono.empty() : Mono.error(failure));
    }

    private Mono<Void> authorize(Input input, ExecutionContext context) {
        return conversations.find(input.conversationId(), context).flatMap(conversation -> {
            if (conversation.state() != Conversation.State.ACTIVE) return Mono.error(new AdmissionException(AI_CONVERSATION_NOT_ACTIVE));
            return sources.pin(input.article(), context).then();
        });
    }

    private Mono<Row> insert(String key, String digest, Payload payload, ExecutionContext context) {
        var now = Instant.now();
        return db.sql("""
                INSERT INTO arte_article_chat_auto_preparation
                    (preparation_key, owner_digest, input_digest, payload, quote_until, prepare_until)
                VALUES (:key,:owner,:digest,:payload,:quote,:prepare)
                ON DUPLICATE KEY UPDATE preparation_key=preparation_key
                """).bind("key", key).bind("owner", owner(context)).bind("digest", digest).bind("payload", json.write(payload))
                .bind("quote", local(now.plus(QUOTE_TTL))).bind("prepare", local(now.plus(PREPARE_TTL)))
                .fetch().rowsUpdated().then(required(key, context));
    }

    private Mono<Row> required(String key, ExecutionContext context) {
        return find(key, context).switchIfEmpty(Mono.error(new AdmissionException(AI_NOT_FOUND)));
    }

    private Mono<Row> find(String key, ExecutionContext context) {
        if (key == null || !key.matches("[a-f0-9]{64}")) return Mono.empty();
        return db.sql("""
                SELECT input_digest, payload, quote_until, prepare_until, execution_until
                FROM arte_article_chat_auto_preparation WHERE preparation_key=:key AND owner_digest=:owner
                """).bind("key", key).bind("owner", owner(context)).map((r, meta) -> new Row(key, r.get("input_digest", String.class),
                json.read(r.get("payload", String.class), Payload.class),
                instant(r.get("quote_until", LocalDateTime.class)), instant(r.get("prepare_until", LocalDateTime.class)),
                instant(r.get("execution_until", LocalDateTime.class)))).one();
    }

    private static String owner(ExecutionContext context) {
        return CanonicalJson.digest(ExecutionOwners.from(context));
    }

    private static ExecutionContext execution(String key, Input input, ExecutionContext context, Instant deadline) {
        return new ExecutionContext(executionId(key), context.traceId(), context.authorization(), deadline, null, input.budgetRef(),
                context.releaseRef(), ContentDigests.key("article-chat-classifier-operation-v1", key));
    }

    private static String executionId(String key) {
        return ContentDigests.key("article-chat-classifier-execution-v1", key);
    }

    private static LocalDateTime local(Instant time) {
        return time.atOffset(ZoneOffset.UTC).toLocalDateTime();
    }

    private static Instant instant(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }
}
