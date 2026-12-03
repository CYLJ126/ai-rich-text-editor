package com.arte.app.platform.ai.image;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.VisionInput;
import com.arte.ai.pojo.media.MediaRequest;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.request.ConversationRequests.Scope;
import com.arte.app.platform.ai.image.R2dbcAiImages.Image;
import com.arte.app.platform.article.R2dbcArticleAiOperations;
import com.arte.article.application.ArticleAiService;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ArtifactRef;
import com.arte.core.pojo.reference.DefinitionRef;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.codec.multipart.FilePartEvent;
import org.springframework.http.codec.multipart.PartEvent;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 在预先初始化的隔离 MySQL 中验证草稿幂等、文件持久化、进程接管和过期回收。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
@EnabledIfEnvironmentVariable(named = "ARTE_M2_IT_MYSQL_PORT", matches = "\\d+")
class AiImageUploadMySqlIT {
    private static final Duration WAIT = Duration.ofSeconds(12);
    private final ExecutionOwner owner = new ExecutionOwner("tenant", UUID.randomUUID().toString(), "subject");
    private final String chat = UUID.randomUUID().toString();
    private final Instant initial = Instant.parse("2026-12-03T02:00:00Z");
    @TempDir Path files;
    private DatabaseClient db;
    private R2dbcAiImages store;
    private TransactionalOperator transaction;

    @BeforeEach
    void connect() {
        ConnectionFactory factory = ConnectionFactories.get(ConnectionFactoryOptions.parse(
                        "r2dbc:mysql://127.0.0.1:" + System.getenv("ARTE_M2_IT_MYSQL_PORT") + "/arte_image_m2")
                .mutate().option(ConnectionFactoryOptions.USER, System.getenv("ARTE_M2_IT_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_M2_IT_MYSQL_PASSWORD")).build());
        db = DatabaseClient.create(factory);
        R2dbcTransactionManager manager = new R2dbcTransactionManager(factory);
        store = new R2dbcAiImages(db, manager);
        transaction = TransactionalOperator.create(manager);
    }

    @Test
    @SuppressWarnings("unchecked")
    void generatedImageIsOnlyReadableAfterPublicationAndCanBeUsedAsInput() throws Exception {
        Clock clock = Clock.systemUTC();
        AiImageUploads uploads = service("local", clock.instant(), mock(AiQiniuImages.class));
        AiGeneratedImages generated = new AiGeneratedImages(uploads, store);
        AiChatImageAccess access = new AiChatImageAccess(store, uploads, mock(ObjectProvider.class), db, clock, true);
        ExecutionAuthorization authorization = new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), "test",
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of(AdmissionAuthorization.CONVERSATION), "grant");
        ExecutionContext context = new ExecutionContext("output-" + UUID.randomUUID(), "trace", authorization, clock.instant().plusSeconds(60),
                null, null, "release", "generated-output");
        MediaRequest input = new MediaRequest(MediaRequest.MediaKind.IMAGE, "一张测试图片", List.of(),
                new MediaRequest.ImageOptions("1024x1024", "standard", "png"));
        InvocationRequest<MediaRequest> request = new InvocationRequest<>(new DefinitionRef("capability", "image", "1"),
                new DefinitionRef("binding", "image", "1"), input.kind(), input,
                new ExecutionOptions(context.deadline(), 1, 16_384, 0, 0, Duration.ofSeconds(60)), context);
        Invocation invocation = new Invocation(request, "a".repeat(64), new Invocation.ConversationLink(chat, 0, "media-turn"),
                null, null, Invocation.State.ACCEPTED, 0, null, null, null, clock.instant(), clock.instant());
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_RGB), "png", encoded));
        byte[] png = encoded.toByteArray();
        ArtifactRef ref = generated.stage(owner, invocation, png).block(WAIT);
        assertNotNull(ref);
        Image staged = store.internal(ref.artifactId()).block(WAIT);
        assertNotEquals(ref.artifactId(), staged.attempt());
        assertEquals(ref, generated.stage(owner, invocation, png).block(WAIT));
        assertEquals(staged.object(), store.internal(ref.artifactId()).block(WAIT).object());
        assertThrows(AiUploadFailure.class, () -> uploads.preview(owner, chat, ref.artifactId(), 1).block(WAIT));
        transaction.transactional(generated.publish(owner, invocation, ref)).block(WAIT);
        Image view = uploads.preview(owner, chat, ref.artifactId(), 1).block(WAIT);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        for (byte[] chunk : uploads.previewBytes(view, Mono::empty).collectList().block(WAIT)) {
            received.writeBytes(chunk);
        }
        assertArrayEquals(png, received.toByteArray());
        assertThrows(AiUploadFailure.class, () -> uploads.preview(owner, "another-chat", ref.artifactId(), 1).block(WAIT));
        assertEquals(ref, access.draft(context, chat, new com.arte.ai.spi.vision.ChatImages.Draft(ref.artifactId(), 1, true, false)).block(WAIT));
        VisionInput vision = access.resolve(context, chat, List.of(ref), List.of(), "qwen4-max").block(WAIT);
        ChatMessage question = new ChatMessage("vision-turn", ChatMessage.Role.USER,
                List.of(new ChatMessage.Artifact(ChatMessage.Modality.IMAGE, ref)), List.of(), null);
        transaction.transactional(access.bind(context, vision, "vision-turn", "vision-candidate", question)).block(WAIT);
        assertTrue(access.payload(context, vision).block(WAIT).get(ref).startsWith("data:image/png;base64,"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void bindsVersionsAtomicallyAndReadsHistoryOnlyWhileReferencesAreActive() throws Exception {
        Clock now = Clock.systemUTC();
        AiQiniuImages qiniu = mock(AiQiniuImages.class);
        AiImageUploads uploads = service("local", now.instant(), qiniu);
        ObjectProvider<R2dbcArticleAiOperations> articles = mock(ObjectProvider.class);
        AiChatImageAccess access = new AiChatImageAccess(store, uploads, articles, db, now, true);
        ExecutionAuthorization authorization = new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), "test",
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of(AdmissionAuthorization.CONVERSATION), "grant");
        ExecutionContext context = new ExecutionContext("execution", "trace", authorization, now.instant().plusSeconds(60),
                null, null, "release", null);
        byte[] png = png();
        Image image = uploads.create(owner, chat, "question.png", "image/png", png.length, "register").block(WAIT);
        uploads.upload(owner, chat, image.id(), image.ticket(), "upload", parts(png), Mono::empty).block(WAIT);
        uploads.tick().block(WAIT);
        ArtifactRef original = access.draft(context, chat, new com.arte.ai.spi.vision.ChatImages.Draft(image.id(), 1)).block(WAIT);
        assertNotNull(original);
        assertThrows(RuntimeException.class, () -> access.draft(context, "different-chat",
                new com.arte.ai.spi.vision.ChatImages.Draft(image.id(), 1)).block(WAIT));
        VisionInput input = access.resolve(context, chat, List.of(original), List.of(), "deepseek-flash").block(WAIT);
        assertEquals(List.of(original), input.dependencies());
        assertEquals(1024, input.imageTokens());
        assertThrows(RuntimeException.class, () -> access.payload(context, input).block(WAIT));
        ChatMessage user = new ChatMessage("turn-1", ChatMessage.Role.USER,
                List.of(new ChatMessage.Artifact(ChatMessage.Modality.IMAGE, original)), List.of(), null);
        assertThrows(IllegalStateException.class, () -> transaction.transactional(access.bind(context, input, "turn-1",
                "candidate-1", user).then(Mono.error(new IllegalStateException("rollback")))).block(WAIT));
        assertEquals("READY", uploads.status(owner, chat, image.id()).block(WAIT).state());
        assertFalse(store.referenced(image.id(), 1).block(WAIT));
        transaction.transactional(access.bind(context, input, "turn-1", "candidate-1", user)).block(WAIT);
        assertTrue(store.referenced(input.images().getFirst().derivative().artifactId(), 1).block(WAIT));
        assertTrue(access.payload(context, input).block(WAIT).get(original).startsWith("data:image/"));
        AiImageUploads reopened = service("local", now.instant().plus(Duration.ofHours(25)), qiniu);
        assertEquals("BOUND", reopened.preview(owner, chat, image.id(), 1).block(WAIT).state());

        VisionInput inherited = access.resolve(context, chat, List.of(), input.dependencies(), "qwen4-max").block(WAIT);
        assertEquals(0, inherited.imageTokens());
        assertTrue(access.payload(context, inherited).block(WAIT).isEmpty());
        db.sql("UPDATE arte_ai_image_link SET retired_at = 1 WHERE artifact_id = :id")
                .bind("id", image.id()).fetch().rowsUpdated().block(WAIT);
        assertThrows(RuntimeException.class, () -> access.authorizeRead(context, inherited).block(WAIT));
        assertThrows(AiUploadFailure.class, () -> reopened.preview(owner, chat, image.id(), 1).block(WAIT));
    }

    @Test
    void finalReferenceWaitsForOriginalWorkAndPurgesBothObjectsDespiteLaterUnrelatedWork() throws Exception {
        Instant now = Instant.now();
        String chatKey = com.arte.ai.serialization.CanonicalJson.key(chat);
        db.sql("""
                INSERT INTO arte_ai_conversation (id_key, owner_key, version_no, active_media_invocation, workspace_snapshot)
                VALUES (:chat, :owner, 0, :active, '{}')
                """).bind("chat", chatKey).bind("owner", "a".repeat(64)).bind("active", "b".repeat(64))
                .fetch().rowsUpdated().block(WAIT);
        AiQiniuImages qiniu = mock(AiQiniuImages.class);
        AiImageUploads uploads = service("local", now, qiniu);
        byte[] bytes = png();
        Image draft = uploads.create(owner, chat, "test.png", "image/png", bytes.length, "register").block(WAIT);
        uploads.upload(owner, chat, draft.id(), draft.ticket(), "upload", parts(bytes), Mono::empty).block(WAIT);
        uploads.tick().block(WAIT);
        Image original = store.internal(draft.id()).block(WAIT);
        Image derivative = store.derivative(original).block(WAIT);
        transaction.transactional(store.bind(original, derivative, chat, "first", "candidate-a", 0)).block(WAIT);
        db.sql("""
                INSERT INTO arte_ai_image_link
                    (artifact_id, content_version, conversation_key, turn_id, candidate_id, role, position_no)
                SELECT artifact_id, content_version, conversation_key, 'second', 'candidate-b', role, position_no
                FROM arte_ai_image_link WHERE artifact_id IN (:id, :derived) AND turn_id = 'first'
                """).bind("id", original.id()).bind("derived", derivative.id()).fetch().rowsUpdated().block(WAIT);

        assertThrows(AiUploadFailure.class, () -> uploads.retire(owner, chat, draft.id(), 2, "first").block(WAIT));
        assertThrows(AiUploadFailure.class, () -> uploads.retire(owner, chat, draft.id(), 1, "another-turn").block(WAIT));
        uploads.retire(owner, chat, draft.id(), 1, "first").block(WAIT);
        uploads.cleanup().block(WAIT);
        assertEquals("BOUND", uploads.preview(owner, chat, draft.id(), 1).block(WAIT).state());
        uploads.retire(owner, chat, draft.id(), 1, "second").block(WAIT);
        uploads.cleanup().block(WAIT);
        assertThrows(AiUploadFailure.class, () -> uploads.preview(owner, chat, draft.id(), 1).block(WAIT));
        assertTrue(Files.exists(files.resolve(original.object())));
        assertTrue(Files.exists(files.resolve(derivative.object())));

        db.sql("""
                UPDATE arte_ai_conversation SET active_media_invocation = NULL, active_invocation = :unrelated
                WHERE id_key = :chat
                """).bind("chat", chatKey).bind("unrelated", "c".repeat(64)).fetch().rowsUpdated().block(WAIT);
        Path failedObject = files.resolve(derivative.object());
        Files.delete(failedObject);
        Files.createDirectory(failedObject);
        Path blocker = Files.writeString(failedObject.resolve("undeletable-fixture"), "test");
        service("local", now.plus(Duration.ofMinutes(5)), qiniu).cleanup().block(WAIT);
        long started = db.sql("SELECT unreferenced_at FROM arte_ai_image WHERE artifact_id = :id AND purged_at IS NULL")
                .bind("id", draft.id()).mapValue(Long.class).one().block(WAIT);
        assertTrue(Files.exists(blocker));
        Files.delete(blocker);
        Files.delete(failedObject);
        Files.write(failedObject, bytes);

        AiImageUploads restarted = service("local", now.plus(Duration.ofMinutes(9)), qiniu);
        restarted.cleanup().block(WAIT);
        restarted.retire(owner, chat, draft.id(), 1, "second").block(WAIT);
        assertFalse(Files.exists(files.resolve(original.object())));
        assertFalse(Files.exists(files.resolve(derivative.object())));
        assertEquals(1, db.sql("""
                SELECT CASE WHEN unreferenced_at = :started AND purged_at >= unreferenced_at AND object_key IS NULL
                    AND file_name IS NULL THEN 1 ELSE 0 END
                FROM arte_ai_image WHERE artifact_id = :id
                """).bind("id", draft.id()).bind("started", started).mapValue(Integer.class).one().block(WAIT));
    }

    @Test
    void stagesPersistentlyOnLocalThenAnotherWorkerPublishesAndCleans() throws Exception {
        AiQiniuImages qiniu = mock(AiQiniuImages.class);
        AiImageUploads before = service("local", initial, qiniu);
        byte[] png = largePng();
        Image draft = before.create(owner, chat, "first.png", "image/png", png.length, "register").block(WAIT);
        assertNotNull(draft);
        assertEquals(draft.id(), before.create(owner, chat, "first.png", "image/png", png.length, "register").block(WAIT).id());
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(AiUploadFailure.class,
                () -> before.create(owner, chat, "other.png", "image/png", png.length, "register").block(WAIT)).code);
        assertThrows(AiUploadFailure.class, () -> before.preview(owner, chat, draft.id(), 1).block(WAIT));
        Image staged = before.upload(owner, chat, draft.id(), draft.ticket(), "file", parts(png), Mono::empty).block(WAIT);
        assertNotNull(staged);
        assertEquals("PROCESSING", staged.state());
        assertArrayEquals(png, Files.readAllBytes(files.resolve(staged.object())));
        assertNoChunkTable();

        AiImageUploads after = service("local", initial.plusSeconds(2), qiniu);
        after.tick().block(WAIT);
        Image ready = after.preview(owner, chat, draft.id(), 1).block(WAIT);
        assertNotNull(ready);
        ByteArrayOutputStream preview = new ByteArrayOutputStream();
        for (byte[] chunk : after.previewBytes(ready, Mono::empty).collectList().block(WAIT)) {
            preview.writeBytes(chunk);
        }
        assertArrayEquals(png, preview.toByteArray());
        String derivativeKey = R2dbcAiImages.objectKey(ready.id(), ready.attempt(), true);
        assertTrue(Files.isRegularFile(files.resolve(derivativeKey)));
        assertNotNull(ready.derived());
        assertEquals("READY", after.upload(owner, chat, draft.id(), draft.ticket(), "file", parts(png), Mono::empty).block(WAIT).state());
        byte[] different = png.clone();
        different[10] ^= 1;
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(AiUploadFailure.class,
                () -> after.upload(owner, chat, draft.id(), draft.ticket(), "file", parts(different), Mono::empty).block(WAIT)).code);
        assertThrows(AiUploadFailure.class, () -> after.preview(new ExecutionOwner(owner.tenantId(), owner.workspaceId(), "other"),
                chat, draft.id(), 1).block(WAIT));

        AiImageUploads expired = service("local", initial.plus(Duration.ofHours(24)), qiniu);
        assertThrows(AiUploadFailure.class, () -> expired.preview(owner, chat, draft.id(), 1).block(WAIT));
        expired.tick().block(WAIT);
        assertEquals("EXPIRED", expired.status(owner, chat, draft.id()).block(WAIT).state());
        assertFalse(Files.exists(files.resolve(ready.object())));
        assertFalse(Files.exists(files.resolve(derivativeKey)));
        verifyNoInteractions(qiniu);
    }

    @Test
    void recoversQiniuObjectWithLocalSelectedForNewUploads() throws Exception {
        AiQiniuImages qiniu = mock(AiQiniuImages.class);
        byte[] png = png();
        HashMap<String, byte[]> objects = new HashMap<String, byte[]>();
        doAnswer(call -> {
            String key = call.getArgument(0);
            objects.put(key, Files.readAllBytes(call.getArgument(1)));
            if (key.endsWith("/original")) {
                throw AiUploadFailure.storage();
            }
            return null;
        }).when(qiniu).write(anyString(), any(), anyLong());
        when(qiniu.open(anyString(), anyLong())).thenAnswer(call -> new ByteArrayInputStream(objects.get(call.getArgument(0))));
        doAnswer(call -> { objects.remove(call.getArgument(0)); return null; }).when(qiniu).delete(anyString());

        AiImageUploads before = service("qiniu", initial, qiniu);
        Image draft = before.create(owner, chat, "qiniu.png", "image/png", png.length, "register").block(WAIT);
        assertThrows(AiUploadFailure.class, () -> before.upload(owner, chat, draft.id(), draft.ticket(), "file", parts(png), Mono::empty).block(WAIT));
        String originalKey = before.status(owner, chat, draft.id()).block(WAIT).object();
        assertArrayEquals(png, objects.get(originalKey));
        assertThrows(AiUploadFailure.class, () -> before.preview(owner, chat, draft.id(), 1).block(WAIT));

        AiImageUploads after = service("local", initial.plus(Duration.ofMinutes(4)), qiniu);
        after.tick().block(WAIT);
        Image ready = after.preview(owner, chat, draft.id(), 1).block(WAIT);
        assertNotNull(ready);
        assertEquals(originalKey, ready.object());
        assertNoChunkTable();
        assertFalse(Files.exists(files.resolve(ready.object())));
        Image removed = after.remove(owner, chat, draft.id(), ready.version(), "remove").block(WAIT);
        assertEquals(removed.version(), after.remove(owner, chat, draft.id(), ready.version(), "remove").block(WAIT).version());
        assertThrows(AiUploadFailure.class, () -> after.preview(owner, chat, draft.id(), 1).block(WAIT));
        after.tick().block(WAIT);
        assertTrue(objects.isEmpty());
    }

    @Test
    void workspaceQuotaAppliesAcrossSubjectsAndLateWorkerCannotReviveRemovedDraft() throws Exception {
        AiQiniuImages qiniu = mock(AiQiniuImages.class);
        AiImageUploads service = service("local", initial, qiniu);
        byte[] png = png();
        Image draft = service.create(owner, chat, "first.png", "image/png", png.length, "original").block(WAIT);
        Image staged = service.upload(owner, chat, draft.id(), draft.ticket(), "data", parts(png), Mono::empty).block(WAIT);
        long now = initial.toEpochMilli();
        Image worker = store.claim(staged, now).block(WAIT);
        service.remove(owner, chat, draft.id(), worker.version(), "remove").block(WAIT);
        store.publish(worker, new AiImageDecoder.ImageInfo(4, 3, 1, "image/png", png.length, 4, 3),
                AiImageFiles.digest(png), now).block(WAIT);
        assertEquals("REMOVED", service.status(owner, chat, draft.id()).block(WAIT).state());
        assertTrue(Files.exists(files.resolve(staged.object())));
        service("local", initial.plus(Duration.ofMinutes(7)), qiniu).cleanup().block(WAIT);
        assertFalse(Files.exists(files.resolve(staged.object())));

        ExecutionOwner one = new ExecutionOwner(owner.tenantId(), "limited-" + owner.workspaceId(), "one");
        long reservation = 24L * AiImageFiles.MIB;
        for (int i = 0; i < 10; i++) {
            ExecutionOwner subject = new ExecutionOwner(one.tenantId(), one.workspaceId(), "owner-" + i % 3);
            store.create(subject, chat, "big.png", "image/png", 8 * AiImageFiles.MIB,
                    "request-" + i, "local", reservation, now).block(WAIT);
        }
        assertEquals(AiUploadFailure.LIMIT, assertThrows(AiUploadFailure.class,
                () -> store.create(one, "another-chat", "big.png", "image/png", 8 * AiImageFiles.MIB,
                        "last", "local", reservation, now).block(WAIT)).code);
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpAcceptsMultipartAndRechecksArticleAccessForPreview() throws Exception {
        AiHttpContext contexts = mock(AiHttpContext.class);
        ConversationService conversations = mock(ConversationService.class);
        AdmissionAuthorization authorization = mock(AdmissionAuthorization.class);
        ArticleActorResolver actors = mock(ArticleActorResolver.class);
        ObjectProvider<ArticleAiService.ReactiveOperations> provider = mock(ObjectProvider.class);
        ArticleAiService.ReactiveOperations linked = mock(ArticleAiService.ReactiveOperations.class);
        when(provider.getIfAvailable()).thenReturn(linked);
        when(actors.resolve(nullable(Authentication.class))).thenReturn(Mono.just(mock(TrustedActor.class)));
        when(linked.linkedArticle(any(), any(), eq(chat))).thenReturn(Mono.just("article-1"));
        AtomicBoolean revoked = new AtomicBoolean();
        when(linked.requireRead(any(), any())).thenReturn(Mono.defer(() -> revoked.get()
                ? Mono.error(new com.arte.article.contract.ArticleFailure(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED))
                : Mono.empty()));
        Set<String> scopes = Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.INVOKE);
        ExecutionAuthorization grant = new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), "test", ExecutionPrincipal.Kind.USER),
                owner.tenantId(), owner.workspaceId(), scopes, "grant");
        ExecutionContext context = new ExecutionContext("execution", "trace", grant, Instant.now().plusSeconds(60), null, null, "release", null);
        when(contexts.create(nullable(Authentication.class), any(), anySet(), any(), isNull(), nullable(String.class)))
                .thenReturn(Mono.just(context));
        when(authorization.requireWrite(eq(context), anyString())).thenReturn(Mono.just(context));
        when(authorization.requireFreshRead(eq(context), anyString())).thenReturn(Mono.just(context));
        when(conversations.find(chat, context)).thenReturn(Mono.just(new Conversation(chat, owner, "name", 0, null,
                java.util.List.of(), Conversation.State.ACTIVE, initial, initial)));
        AiProperties props = mock(AiProperties.class);
        AiProperties.Limits limits = mock(AiProperties.Limits.class);
        when(props.limits()).thenReturn(limits);
        when(limits.maximumTimeout()).thenReturn(Duration.ofSeconds(60));
        AiImageUploads service = service("local", initial, mock(AiQiniuImages.class));
        WebTestClient http = WebTestClient.bindToController(new AiImageController(contexts, service, conversations,
                authorization, actors, provider, db, props)).configureClient().responseTimeout(WAIT).build();
        Scope scope = new Scope(owner.tenantId(), owner.workspaceId());
        byte[] png = png();
        http.post().uri("/ai/images/uploads").header("Idempotency-Key", "register")
                .bodyValue(new AiImageController.Create(scope, chat, "test.png", "image/png", png.length))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.data.state").isEqualTo("UPLOADING");
        Image row = service.create(owner, chat, "test.png", "image/png", png.length, "register").block(WAIT);
        MultipartBodyBuilder parts = new MultipartBodyBuilder();
        parts.part("file", new ByteArrayResource(png)).filename("test.png").contentType(MediaType.IMAGE_PNG);
        http.post().uri(builder -> builder.path("/ai/images/uploads/{id}/content").queryParam("tenantId", owner.tenantId())
                        .queryParam("workspaceId", owner.workspaceId()).queryParam("conversationId", chat).build(row.id()))
                .header("Idempotency-Key", "file").header("Upload-Ticket", row.ticket()).contentType(MediaType.MULTIPART_FORM_DATA)
                .bodyValue(parts.build()).exchange().expectStatus().isAccepted().expectBody().jsonPath("$.data.state").isEqualTo("PROCESSING");
        service.tick().block(WAIT);
        java.util.function.Function<org.springframework.web.util.UriBuilder, java.net.URI> uri = builder -> builder
                .path("/ai/images/{id}/content").queryParam("tenantId", owner.tenantId()).queryParam("workspaceId", owner.workspaceId())
                .queryParam("conversationId", chat).queryParam("version", 1).build(row.id());
        http.get().uri(uri).exchange().expectStatus().isOk().expectHeader().contentType(MediaType.IMAGE_PNG)
                .expectHeader().valueEquals("Cache-Control", "private, no-store").expectBody(byte[].class).isEqualTo(png);
        revoked.set(true);
        http.get().uri(uri).exchange().expectStatus().isNotFound();
    }

    @Test
    void recoversLocalFileAfterAnAmbiguousWriteWithQiniuSelectedForNewUploads() throws Exception {
        AiQiniuImages qiniu = mock(AiQiniuImages.class);
        AiLocalImages local = spy(new AiLocalImages("local", files.toString()));
        doAnswer(call -> {
            call.callRealMethod();
            throw AiUploadFailure.storage();
        }).when(local).write(anyString(), any(), anyLong());

        AiImageUploads before = new AiImageUploads(store, local, qiniu, Clock.fixed(initial, ZoneOffset.UTC), "local",
                AiImageFiles.MAX_UPLOAD, AiImageFiles.MAX_DERIVATIVE);
        byte[] png = png();
        Image draft = before.create(owner, chat, "first.png", "image/png", png.length, "register").block(WAIT);
        assertThrows(AiUploadFailure.class, () -> before.upload(owner, chat, draft.id(), draft.ticket(),
                "file", parts(png), Mono::empty).block(WAIT));
        Image pending = before.status(owner, chat, draft.id()).block(WAIT);
        assertArrayEquals(png, Files.readAllBytes(files.resolve(pending.object())));
        assertThrows(AiUploadFailure.class, () -> before.preview(owner, chat, draft.id(), 1).block(WAIT));

        AiImageUploads after = service("qiniu", initial.plus(Duration.ofMinutes(4)), qiniu);
        after.drain().block(WAIT);
        Image ready = after.preview(owner, chat, draft.id(), 1).block(WAIT);
        assertEquals("local", ready.backend());
        assertEquals(pending.object(), ready.object());
        assertArrayEquals(png, after.previewBytes(ready, Mono::empty).blockFirst(WAIT));
        verifyNoInteractions(qiniu);
    }

    private AiImageUploads service(String backend, Instant instant, AiQiniuImages qiniu) {
        return new AiImageUploads(store, new AiLocalImages(backend, files.toString()), qiniu,
                Clock.fixed(instant, ZoneOffset.UTC), backend, AiImageFiles.MAX_UPLOAD, AiImageFiles.MAX_DERIVATIVE);
    }

    private void assertNoChunkTable() {
        assertEquals(0L, db.sql("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'arte_ai_image_chunk'
                """).mapValue(Long.class).one().block(WAIT));
    }

    private static Flux<PartEvent> parts(byte[] bytes) {
        return FilePartEvent.create("file", "input.png", MediaType.IMAGE_PNG,
                Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes))).cast(PartEvent.class);
    }

    private static byte[] largePng() throws Exception {
        BufferedImage image = new BufferedImage(420, 360, BufferedImage.TYPE_INT_RGB);
        Random colors = new Random(2048);
        for (int x = 0; x < image.getWidth(); x++) {
            for (int y = 0; y < image.getHeight(); y++) {
                image.setRGB(x, y, colors.nextInt());
            }
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        ImageIO.write(image, "png", buffer);
        return buffer.toByteArray();
    }

    private static byte[] png() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", buffer);
        return buffer.toByteArray();
    }
}
