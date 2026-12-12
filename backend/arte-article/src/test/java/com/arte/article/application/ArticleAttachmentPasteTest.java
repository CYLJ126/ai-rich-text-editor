package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.infrastructure.ArticleTestSql;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;
import static com.arte.core.enums.platform.PrincipalKindEnum.USER;
import static com.arte.core.enums.platform.PrincipalStatusEnum.ACTIVE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ArticleAttachmentPasteTest {

    @Test
    void expandsBodyReferencesAndPreservesTheZipReferenceLimit() {
        assertEquals(Set.of("same-file"), ArticleFileExchangeService.zipAttachmentIds(repeatedAttachmentDocument(32)));
        assertEquals(LIMIT_EXCEEDED, assertThrows(ArticleFailure.class,
                () -> ArticleFileExchangeService.zipAttachmentIds(repeatedAttachmentDocument(33))).code());
        assertEquals(256, ArticleAttachmentService.locatedReferences(repeatedAttachmentDocument(256)).size());
        assertEquals(ATTACHMENT_REFERENCE_LIMIT, assertThrows(ArticleFailure.class,
                () -> ArticleAttachmentService.locatedReferences(repeatedAttachmentDocument(257))).code());
    }

    private static String repeatedAttachmentDocument(int count) {
        var document = JsonMapper.builder().build().createObjectNode().put("type", "doc");
        var content = document.putArray("content");
        for (int i = 0; i < count; i++) {
            content.addObject().put("type", "fileAttachment").putObject("attrs")
                    .put("nodeId", "file-" + i).put("attachmentId", "same-file").put("name", "附件.pdf");
        }
        return document.toString();
    }

    @Test
    void validatesBothScopesAndCopiesInlineAndChunkedAttachments() throws Exception {
        try (var db = ArticleTestSql.open()) {
            for (String stage : List.of("ac0", "ac3")) {
                String ddl = Files.readString(Path.of("scripts/arte-article-" + stage + "-ddl-mysql.sql"))
                        .replace(" character set ascii collate ascii_bin", "")
                        .replaceAll("(?im)^\\h*engine\\h*=.*\\R", "").replace("json_valid(canonical_json)", "canonical_json is json")
                        .replaceAll("(?i)\\b(?:long|medium)?blob\\b", "VARBINARY");
                db.install(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8)));
            }
            var source = new Scope("tenant", "source-space");
            var destination = new Scope("tenant", "destination-space");
            var target = new Target(destination, "destination-article");
            var actor = new TrustedActor(new Principal("editor", USER, ACTIVE), Instant.parse("2026-11-16T00:00:00Z"));
            var tx = mock(SynchronousTransactionRunner.class);
            when(tx.isTransactionActive()).thenReturn(true);
            when(tx.required(any())).thenAnswer(call -> db.required(call.<Supplier<?>>getArgument(0)));
            when(tx.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
            var context = new ArticlePersistenceContext(db, tx);
            var store = new ArticleAttachmentStore(context);
            var articles = new ArticleDocumentStore(context);
            articles.create(target, "目标文章", "editor", null, actor.authenticatedAt());
            var authorization = mock(AuthorizationService.class);
            var denied = new HashSet<Action>();
            doAnswer(call -> {
                AccessRequest check = call.getArgument(1);
                if (denied.contains(check.action())) throw new ArticleFailure(ACCESS_DENIED);
                return null;
            }).when(authorization).requireInCurrentTransaction(eq(actor), any());
            var guard = mock(WorkspaceWriteGuard.class);
            when(guard.inCurrentTransaction(eq(actor), anyList(), any())).thenAnswer(call -> {
                var checks = call.<List<AccessRequest>>getArgument(1);
                assertTrue(checks.size() <= 100, "工作空间门控单批最多接受 100 项检查");
                for (AccessRequest check : checks) {
                    authorization.requireInCurrentTransaction(actor, check);
                }
                return call.<Supplier<?>>getArgument(2).get();
            });
            var identities = mock(IdentityProvider.class);
            when(identities.findBySubjectId("editor")).thenReturn(Optional.of(actor.principal()));
            when(identities.findCurrentBySubjectId("editor")).thenReturn(Optional.of(actor.principal()));
            var receipts = mock(CommandReceiptStore.class);
            var saved = new HashMap<CommandIdentity, StoredCommandReceipt>();
            when(receipts.findCurrent(any())).thenAnswer(call -> Optional.ofNullable(saved.get(call.getArgument(0))));
            when(receipts.insertIfAbsent(any())).thenAnswer(call -> {
                StoredCommandReceipt receipt = call.getArgument(0);
                return saved.putIfAbsent(receipt.identity(), receipt) == null;
            });
            var commands = new ArticleOrganizationCommands(authorization, guard, tx, identities, receipts,
                    mock(SynchronousOutboxStore.class), mock(AuditSink.class), () -> UUID.randomUUID().toString(),
                    Clock.fixed(actor.authenticatedAt(), ZoneOffset.UTC));
            var descriptors = mock(ArticleResourceAccess.class);
            when(descriptors.findCurrent(any())).thenReturn(Optional.of(mock(ResourceDescriptor.class)));
            var service = new ArticleAttachmentService(store, articles, commands, descriptors, mock(ResourceRegistrationService.class), tx);

            var files = List.of(
                    new SourceFile("image", "图片.png", "image/png", Base64.getDecoder().decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aDQ0AAAAASUVORK5CYII=")),
                    new SourceFile("audio", "音频.wav", "audio/wav", "RIFF....WAVE".getBytes(StandardCharsets.US_ASCII)),
                    new SourceFile("video", "视频.mp4", "video/mp4", "....ftyp....".getBytes(StandardCharsets.US_ASCII)),
                    new SourceFile("file", "附件.pdf", "application/octet-stream", "document".getBytes(StandardCharsets.US_ASCII)));
            for (var file : files) {
                Instant now = actor.authenticatedAt();
                store.create(new Attachment(source, file.id(), file.name(), file.media(), file.bytes().length,
                        ArticleAnchors.digest(file.bytes()), "UPLOADING", 0, now.plusSeconds(60)), "author", now);
                assertTrue(store.ready(source, file.id(), file.bytes(), now.plusSeconds(3600), false));
            }
            var ids = files.stream().map(SourceFile::id).toList();
            var meta = new CommandMeta("paste-all", "test-paste");
            for (Action action : List.of(ARTICLE_ATTACHMENT_READ, ARTICLE_ATTACHMENT_CREATE, ARTICLE_EDIT, ARTICLE_ATTACHMENT_ATTACH)) {
                denied.add(action);
                var rejected = new CommandMeta("denied-" + action.value().replace(':', '-'), "test-paste");
                assertEquals(ACCESS_DENIED, assertThrows(ArticleFailure.class,
                        () -> service.copyForPaste(actor, source, target, rejected, ids)).code());
                assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM arte_article_attachment WHERE workspace_id=?",
                        Long.class, destination.workspaceId()));
                denied.clear();
            }
            var copied = service.copyForPaste(actor, source, target, meta, ids);
            verify(authorization, atLeastOnce()).requireInCurrentTransaction(actor,
                    request(destination, ArticleCollaborationService.ref(target), ARTICLE_EDIT));
            verify(authorization, atLeastOnce()).requireInCurrentTransaction(actor,
                    request(destination, new ResourceRef(destination.tenantId(), WORKSPACE, destination.workspaceId()), ARTICLE_ATTACHMENT_CREATE));
            var document = JsonMapper.builder().build().createObjectNode().put("type", "doc");
            var content = document.putArray("content");
            for (var file : files) {
                var ref = copied.attachments().get(file.id());
                verify(authorization, atLeastOnce()).requireInCurrentTransaction(actor,
                        request(source, new ResourceRef(source.tenantId(), ARTICLE_ATTACHMENT, file.id()), ARTICLE_ATTACHMENT_READ));
                assertNotEquals(file.id(), ref.id());
                assertEquals(file.media(), ref.mediaType());
                var stored = store.bytes(destination, ref.id()).orElseThrow();
                assertEquals(file.name(), stored.name());
                assertArrayEquals(file.bytes(), stored.payload());
                String nodeType = file.id().equals("file") ? "fileAttachment" : file.id();
                var attrs = content.addObject().put("type", nodeType).putObject("attrs")
                        .put("nodeId", "block-" + file.id()).put("attachmentId", ref.id());
                if (nodeType.equals("fileAttachment")) attrs.put("name", file.name());
            }
            var canonical = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true)
                    .validate(new DocumentInput(SCHEMA_VERSION, document.toString()));
            tx.required(() -> {
                service.bind(actor, target, canonical, null, 1, 0, null, null);
                return null;
            });
            for (var ref : copied.attachments().values()) {
                assertTrue(store.contains(target, "REVISION", target.articleId(), 1, ref.id(), false));
                assertFalse(store.contains(target, "REVISION", target.articleId(), 1, ids.getFirst(), false));
            }
            var canvasImage = copied.attachments().get("image");
            var imageFile = files.getFirst();
            String whiteboard = "{\"format\":\"arte-whiteboard-v1\",\"scene\":{\"type\":\"excalidraw\",\"appState\":{\"viewBackgroundColor\":\"#ffffff\"},\"elements\":["
                    + "{\"id\":\"picture\",\"type\":\"image\",\"fileId\":\"file-1\",\"x\":0,\"y\":0,\"width\":1,\"height\":1,\"angle\":0}]},\"assets\":["
                    + "{\"fileId\":\"file-1\",\"attachmentId\":\"" + canvasImage.id() + "\",\"mediaType\":\"image/png\",\"size\":" + imageFile.bytes().length
                    + ",\"sha256\":\"" + ArticleAnchors.digest(imageFile.bytes()) + "\"}]}";
            denied.add(ARTICLE_ATTACHMENT_ATTACH);
            assertEquals(ACCESS_DENIED, assertThrows(ArticleFailure.class, () -> tx.required(() -> {
                service.bindCanvas(actor, target, "CANVAS_DRAFT", "canvas-draft", 1, whiteboard, null);
                return null;
            })).code());
            denied.clear();
            tx.required(() -> {
                service.bindCanvas(actor, target, "CANVAS_DRAFT", "canvas-draft", 1, whiteboard, null);
                return null;
            });
            assertArrayEquals(imageFile.bytes(), service.canvasAsset(target, canvasImage.id(), "CANVAS_DRAFT", "canvas-draft", 1).bytes());
            tx.required(() -> {
                service.bindCanvas(actor, target, "CANVAS_DRAFT", "canvas-draft", 2, whiteboard, null);
                return null;
            });
            assertFalse(store.contains(target, "CANVAS_DRAFT", "canvas-draft", 1, canvasImage.id(), false));
            assertTrue(store.contains(target, "CANVAS_DRAFT", "canvas-draft", 2, canvasImage.id(), false));
            tx.required(() -> {
                service.bindCanvas(actor, target, "CANVAS_VERSION", "canvas-version", 0, whiteboard, null);
                service.clearCanvasDraft(target, "canvas-draft");
                return null;
            });
            assertFalse(store.contains(target, "CANVAS_DRAFT", "canvas-draft", 2, canvasImage.id(), false));
            assertArrayEquals(imageFile.bytes(), service.canvasAsset(target, canvasImage.id(), "CANVAS_VERSION", "canvas-version", 0).bytes());
            assertThrows(ArticleFailure.class, () -> service.canvasAsset(target, canvasImage.id(), "CANVAS_VERSION", "wrong-version", 0));
            assertEquals(copied, service.copyForPaste(actor, source, target, meta, ids.reversed()));
            assertEquals(NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> service.copyForPaste(actor, destination, target, meta, ids)).code());
            var existing = service.copyForPaste(actor, source, new Target(source, "within-space"), meta, ids);
            assertEquals(Set.copyOf(ids), new HashSet<>(existing.attachments().values().stream()
                    .map(ArticleAttachmentService.ClipboardAttachment::id).toList()));
            var sameSpace = new Target(source, "within-space");
            var bulkIds = new ArrayList<String>();
            byte[] payload = {1};
            Instant now = actor.authenticatedAt();
            for (int i = 0; i < 256; i++) {
                String id = "bulk-file-" + i;
                store.create(new Attachment(source, id, "附件.pdf", "application/octet-stream", payload.length,
                        ArticleAnchors.digest(payload), "UPLOADING", 0, now.plusSeconds(60)), "author", now);
                assertTrue(store.ready(source, id, payload, now.plusSeconds(3600), false));
                bulkIds.add(id);
            }
            assertEquals(Set.copyOf(bulkIds), service.copyForPaste(actor, source, sameSpace, meta, bulkIds).attachments().keySet());
            assertEquals(ATTACHMENT_REFERENCE_LIMIT, assertThrows(ArticleFailure.class,
                    () -> service.copyForPaste(actor, source, sameSpace, meta, Collections.nCopies(257, "file"))).code());
            denied.add(ARTICLE_ATTACHMENT_READ);
            assertEquals(ACCESS_DENIED, assertThrows(ArticleFailure.class,
                    () -> service.copyForPaste(actor, source, target, meta, ids)).code());
            denied.clear();

            var decision = mock(AccessDecision.class);
            when(decision.allowed()).thenReturn(true);
            when(authorization.check(eq(actor), any())).thenReturn(decision);
            var objects = mock(ArticlePrivateObjectStore.class);
            Map<String, byte[]> storedObjects = new HashMap<>();
            doAnswer(call -> {
                storedObjects.put(call.getArgument(0), call.getArgument(1));
                return null;
            }).when(objects).write(anyString(), any(byte[].class));
            when(objects.read(anyString(), anyLong())).thenAnswer(call -> storedObjects.get(call.getArgument(0)));
            var large = new ArticleAttachmentService(store, articles, commands, descriptors, mock(ResourceRegistrationService.class), tx, objects);
            byte[] video = new byte[9 * 1024 * 1024];
            new Random(1).nextBytes(video);
            byte[] header = "....ftyp....".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(header, 0, video, 0, header.length);
            var upload = new CommandMeta("large-video", "test-large");
            var ticket = large.ticket(actor, source, upload, "大视频.mp4", "video/mp4", video.length, ArticleAnchors.digest(video)).value();
            byte[] altered = video.clone();
            altered[altered.length - 1] ^= 1;
            assertEquals(ATTACHMENT_UPLOAD_MISMATCH, assertThrows(ArticleFailure.class, () ->
                    large.complete(actor, source, upload, ticket.id(), new ByteArrayInputStream(altered), altered.length, () -> actor)).code());
            assertTrue(store.part(ticket.id(), 0).isEmpty());
            assertEquals("READY", large.complete(actor, source, upload, ticket.id(), new ByteArrayInputStream(video), video.length,
                    () -> actor).value().state());
            assertEquals("PENDING_PARTS", store.content(source, ticket.id()).orElseThrow().storage());
            assertEquals(ArticleAttachmentService.PART_BYTES, store.part(ticket.id(), 0).orElseThrow().payload().length);
            assertRange(large.download(actor, source, ticket.id(), null, null, null), video);

            String copy = large.copyForPaste(actor, source, target, upload, List.of(ticket.id())).attachments().get(ticket.id()).id();
            for (int part = 0; part < ArticleAttachmentService.partCount(video.length); part++) {
                var copiedPart = store.part(copy, part).orElseThrow();
                storedObjects.put(ArticleAttachmentService.partKey(copy, part), copiedPart.payload());
            }
            db.update("UPDATE arte_article_attachment_part SET payload=NULL WHERE attachment_id=?", copy);
            db.update("UPDATE arte_article_attachment SET storage_state='EXTERNAL_PARTS' WHERE id=?", copy);
            assertRange(large.download(actor, destination, copy, null, null, null), video);
        }
    }

    private static void assertRange(ArticleAttachmentService.Download file, byte[] video) throws Exception {
        int boundary = ArticleAttachmentService.PART_BYTES;
        var range = new ByteArrayOutputStream();
        assertEquals(video.length, file.size());
        file.transfer().write(boundary - 10, 20, range);
        assertArrayEquals(Arrays.copyOfRange(video, boundary - 10, boundary + 10), range.toByteArray());
    }

    private record SourceFile(String id, String name, String media, byte[] bytes) {
    }
}
