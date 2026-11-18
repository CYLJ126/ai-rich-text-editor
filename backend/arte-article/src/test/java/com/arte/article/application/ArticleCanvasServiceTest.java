package com.arte.article.application;

import com.arte.article.contract.ArticleCanvas.*;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.Save;
import com.arte.article.contract.ArticleContracts.SaveReason;
import com.arte.article.contract.ArticleContracts.SyncDraft;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleContracts.CANVAS_SCHEMA_VERSION;
import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.enums.platform.PrincipalKindEnum.USER;
import static com.arte.core.enums.platform.PrincipalStatusEnum.ACTIVE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArticleCanvasServiceTest {

    @Test
    void persistsExactVersionsAndProtectsCanvasBranchesAndCopies() throws Exception {
        try (var db = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "", true)) {
            for (String file : List.of("arte-article-ac0-ddl-mysql.sql", "arte-article-ac11-canvas-ddl-mysql.sql")) {
                String ddl = Files.readString(Path.of("scripts", file)).replace(" character set ascii collate ascii_bin", "")
                        .replaceAll("(?im)^\\h*engine\\h*=[^;\\r\\n]*(;?)", "$1").replace("json_valid(canonical_json)", "canonical_json is json");
                ScriptUtils.executeSqlScript(db.getConnection(), new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8)));
            }
            var tx = mock(PublicTransactionRunner.class);
            var template = new TransactionTemplate(new DataSourceTransactionManager(db));
            when(tx.isTransactionActive()).thenReturn(true);
            when(tx.required(any())).thenAnswer(call -> template.execute(status -> call.<Supplier<?>>getArgument(0).get()));
            when(tx.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
            var context = new ArticlePersistenceContext(db, tx);
            var data = new ArticleCanvasStore(context);
            data.verifySchema();
            var articles = new ArticleJdbcStore(context);
            var access = mock(AuthorizationService.class);
            var decision = mock(AccessDecision.class);
            var allowed = new AtomicBoolean(true);
            when(decision.allowed()).thenAnswer(call -> allowed.get());
            when(access.check(any(), any())).thenReturn(decision);
            when(access.batchCheck(any(), anyList())).thenAnswer(call -> call.<List<?>>getArgument(1).stream().map(ignored -> decision).toList());
            var guard = mock(WorkspaceWriteGuard.class);
            when(guard.inCurrentTransaction(any(), anyList(), any())).thenAnswer(call -> {
                if (!allowed.get()) throw new ArticleFailure(ACCESS_DENIED);
                return call.<Supplier<?>>getArgument(2).get();
            });
            var now = Instant.parse("2026-11-17T00:00:00Z");
            var actor = new TrustedActor(new Principal("author", USER, ACTIVE), now);
            var identities = mock(IdentityProvider.class);
            when(identities.findBySubjectId("author")).thenReturn(Optional.of(actor.principal()));
            when(identities.findCurrentBySubjectId("author")).thenReturn(Optional.of(actor.principal()));
            var receipts = mock(CommandReceiptStore.class);
            var saved = new HashMap<CommandIdentity, StoredCommandReceipt>();
            when(receipts.findCurrent(any())).thenAnswer(call -> Optional.ofNullable(saved.get(call.getArgument(0))));
            when(receipts.find(any())).thenAnswer(call -> Optional.ofNullable(saved.get(call.getArgument(0))));
            when(receipts.insertIfAbsent(any())).thenAnswer(call -> {
                StoredCommandReceipt receipt = call.getArgument(0);
                return saved.putIfAbsent(receipt.identity(), receipt) == null;
            });
            PublicOutboxStore outbox = mock(PublicOutboxStore.class);
            AuditSink audit = mock(AuditSink.class);
            PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
            Clock clock = Clock.fixed(now, ZoneOffset.UTC);
            var commands = new ArticleOrganizationCommands(access, guard, tx, identities, receipts, outbox, audit, ids, clock);
            var codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
            var writing = new ArticleWritingService(articles, codec, null, access, guard, mock(ResourceRegistrationService.class),
                    tx, identities, receipts, outbox, audit, ids, clock, null, null, null, data);
            var service = new ArticleCanvasService(data, articles, writing, codec, commands, tx, receipts, true);
            var target = new Target(new Scope("tenant", "workspace"), "article");
            articles.create(target, "文章", "author", null, now);
            var original = new DocumentInput(SCHEMA_VERSION, """
                    {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"anchor"},"content":[{"type":"text","text":"正文"}]}]}
                    """);
            articles.addRevision(target, 1, "文章", new com.arte.article.contract.ArticleWriting.Metadata("", null),
                    "author", "CREATE", null, codec.validate(original), now);
            Branch first = new Branch("FORMAL", 1, null);
            Position anchor = service.get(actor, location(target, first, "anchor")).targetNode();
            String drawio = "<mxGraphModel><root><mxCell id=\"0\"/><mxCell id=\"1\" parent=\"0\"/></root></mxGraphModel>";
            var initial = save(service, actor, target, first, anchor, "drawio", drawio);
            var command = new Commit(target.scope(), target.articleId(), first, anchor, initial.canvasDraftId(), initial.canvasDraftVersion(), 1L, null);
            var firstReceipt = service.commit(actor, meta("first"), command).value();
            assertEquals(firstReceipt, service.commit(actor, meta("first"), command).value());
            assertEquals(CANVAS_SCHEMA_VERSION, articles.revision(target, 2).orElseThrow().view().document().schemaVersion());
            assertEquals(SCHEMA_VERSION, articles.revision(target, 1).orElseThrow().view().document().schemaVersion());
            Branch second = new Branch("FORMAL", 2, null);
            var firstLocation = location(target, second, firstReceipt.nodeId());
            assertEquals(drawio, service.source(actor, firstLocation, firstReceipt.version().canvasId(),
                    firstReceipt.version().canvasVersionId()).source());
            var fixedVersion = firstReceipt.version();
            assertEquals("PENDING", service.preview(actor, firstLocation, fixedVersion.canvasId(),
                    fixedVersion.canvasVersionId(), 1, "thumbnail").state());
            service.putPreview(actor, firstLocation, fixedVersion.canvasId(), fixedVersion.canvasVersionId(), 1, "thumbnail", new byte[0]);
            assertEquals("FAILED", service.preview(actor, firstLocation, fixedVersion.canvasId(),
                    fixedVersion.canvasVersionId(), 1, "thumbnail").state());
            var image = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(64, 32, BufferedImage.TYPE_INT_RGB), "png", image);
            service.putPreview(actor, firstLocation, fixedVersion.canvasId(), fixedVersion.canvasVersionId(), 1, "thumbnail", image.toByteArray());
            var ready = service.preview(actor, firstLocation, fixedVersion.canvasId(), fixedVersion.canvasVersionId(), 1, "thumbnail");
            assertEquals("READY", ready.state());
            assertTrue(ready.png().length > 0);

            var fresh = articles.revision(target, 2).orElseThrow().view().document();
            writing.save(actor, new Save(meta("text"), target.scope(), target.articleId(), 2, SaveReason.MANUAL_SAVE, "文章",
                    new DocumentInput(CANVAS_SCHEMA_VERSION, fresh.canonicalJson().replace("正文", "新文字"))));
            var position = service.get(actor, firstLocation).targetNode();
            var modified = save(service, actor, target, second, position, "drawio", drawio.replace("<root>", "<root>\n"));
            var edit = new Commit(target.scope(), target.articleId(), second, position, modified.canvasDraftId(),
                    modified.canvasDraftVersion(), 2L, null);
            var updated = service.commit(actor, meta("edit"), edit).value();
            assertEquals(4, updated.revisionNo());
            assertEquals(firstReceipt.version().canvasId(), updated.version().canvasId());
            assertNotEquals(firstReceipt.version().canvasVersionId(), updated.version().canvasVersionId());
            assertTrue(articles.revision(target, 4).orElseThrow().view().document().canonicalJson().contains("新文字"));

            var stale = save(service, actor, target, second, position, "drawio", drawio);
            var staleCommit = new Commit(target.scope(), target.articleId(), second, position, stale.canvasDraftId(),
                    stale.canvasDraftVersion(), 2L, null);
            assertEquals(CANVAS_CONFLICT, assertThrows(ArticleFailure.class,
                    () -> service.commit(actor, meta("stale"), staleCommit)).code());

            Branch fourth = new Branch("FORMAL", 4, null);
            var after = service.get(actor, location(target, fourth, "anchor")).targetNode();
            var copy = service.copy(actor, meta("copy"), new Copy(firstLocation, target.scope(), target.articleId(), fourth, after)).value();
            assertNotEquals(copy.version().canvasId(), firstReceipt.version().canvasId());
            assertEquals(firstReceipt.version().sourceDigest(), copy.version().sourceDigest());

            var other = new Target(target.scope(), "other-article");
            articles.create(other, "副本目标", "author", null, now);
            articles.addRevision(other, 1, "副本目标", new com.arte.article.contract.ArticleWriting.Metadata("", null),
                    "author", "CREATE", null, codec.validate(original), now);
            var destination = service.get(actor, location(other, first, "anchor")).targetNode();
            var acrossArticles = service.copy(actor, meta("copy-across-articles"),
                    new Copy(firstLocation, other.scope(), other.articleId(), first, destination)).value();
            assertNotEquals(copy.version().canvasId(), acrossArticles.version().canvasId());
            assertEquals(drawio, service.source(actor, location(other, second, acrossArticles.nodeId()),
                    acrossArticles.version().canvasId(), acrossArticles.version().canvasVersionId()).source());
            assertEquals(CAPABILITY_NOT_READY, assertThrows(ArticleFailure.class, () -> service.copy(actor, meta("outside-space"),
                    new Copy(firstLocation, new Scope("tenant", "other-space"), "other-article", first, destination))).code());

            var persisted = articles.revision(target, 5).orElseThrow().view().document();
            var privateDraft = writing.createDraft(actor, meta("private"), target, "article-instance", 5, 5, persisted).value();
            var personalBranch = new Branch("DRAFT", 0, privateDraft.draftId());
            var pin = service.get(actor, location(target, personalBranch, firstReceipt.nodeId())).targetNode();
            pin = new Position("INSERT_AFTER", null, null, null, null, firstReceipt.nodeId(), pin.nodeDigest());
            var map = save(service, actor, target, personalBranch, pin, "mindmap", """
                    {"nodeData":{"id":"root","topic":"中心主题","children":[{"id":"one","topic":"分支"}]}}
                    """);
            writing.syncDraft(actor, new SyncDraft(meta("private-text"), target.scope(), target.articleId(), privateDraft.draftId(),
                    "article-instance", 0, 5, 5, new DocumentInput(CANVAS_SCHEMA_VERSION,
                    persisted.canonicalJson().replace("新文字", "私有草稿文字"))));
            var personal = service.commit(actor, meta("personal"), new Commit(target.scope(), target.articleId(), personalBranch, pin,
                    map.canvasDraftId(), map.canvasDraftVersion(), null, 0L)).value();
            assertEquals(2L, personal.draftRevision());
            assertEquals(5, articles.head("tenant", "article", false).orElseThrow().view().revisionNo());
            var personalDocument = articles.draft(target, privateDraft.draftId(), "author", false).orElseThrow().document();
            assertEquals(CANVAS_SCHEMA_VERSION, personalDocument.schemaVersion());
            assertTrue(personalDocument.canonicalJson().contains("私有草稿文字"));

            ArticleCanvasService whiteboards = new ArticleCanvasService(data, articles, writing, codec, commands, tx, receipts, true, true, null);
            Branch copiedBranch = new Branch("FORMAL", 2, null);
            Position whiteboardPosition = whiteboards.get(actor, location(other, copiedBranch, "anchor")).targetNode();
            String whiteboard = ArticleWhiteboardSource.empty();
            DraftReceipt whiteboardDraft = save(whiteboards, actor, other, copiedBranch, whiteboardPosition, "whiteboard", whiteboard);
            Commit whiteboardCommit = new Commit(other.scope(), other.articleId(), copiedBranch, whiteboardPosition,
                    whiteboardDraft.canvasDraftId(), whiteboardDraft.canvasDraftVersion(), 2L, null);
            CommitReceipt savedWhiteboard = whiteboards.commit(actor, meta("whiteboard"), whiteboardCommit).value();
            Location whiteboardLocation = location(other, new Branch("FORMAL", savedWhiteboard.revisionNo(), null), savedWhiteboard.nodeId());
            assertEquals("whiteboard", whiteboards.get(actor, whiteboardLocation).version().canvasType());
            assertTrue(whiteboards.source(actor, whiteboardLocation, savedWhiteboard.version().canvasId(),
                    savedWhiteboard.version().canvasVersionId()).source().contains("arte-whiteboard-v1"));
            assertTrue(new String(whiteboards.nativeSource(actor, whiteboardLocation, savedWhiteboard.version().canvasId(),
                    savedWhiteboard.version().canvasVersionId()), StandardCharsets.UTF_8).contains("excalidraw"));
            whiteboards.putPreview(actor, whiteboardLocation, savedWhiteboard.version().canvasId(), savedWhiteboard.version().canvasVersionId(), 1, "thumbnail", image.toByteArray());
            assertEquals("READY", whiteboards.preview(actor, whiteboardLocation, savedWhiteboard.version().canvasId(), savedWhiteboard.version().canvasVersionId(), 1, "thumbnail").state());
            assertEquals(CAPABILITY_NOT_READY, assertThrows(ArticleFailure.class, () -> save(service, actor, other,
                    new Branch("FORMAL", savedWhiteboard.revisionNo(), null), whiteboards.get(actor, whiteboardLocation).targetNode(), "whiteboard", whiteboard)).code());

            String aiDdl = Files.readString(Path.of("scripts/arte-article-ac11-b2-canvas-ddl-mysql.sql"));
            aiDdl = aiDdl.substring(aiDdl.indexOf("create table if not exists arte_article_canvas_ai_material"))
                    .replace(" character set ascii collate ascii_bin", "").replaceAll("(?im)^\\h*engine\\h*=[^;\\r\\n]*(;?)", "$1");
            ScriptUtils.executeSqlScript(db.getConnection(), new ByteArrayResource(aiDdl.getBytes(StandardCharsets.UTF_8)));
            ArticleCanvasAiFlowFixture.exercise(context, tx, service, writing, commands, actor, other, clock, allowed);

            var disabled = new ArticleCanvasService(data, articles, writing, codec, commands, tx, receipts, false);
            assertEquals("READY", disabled.preview(actor, firstLocation, fixedVersion.canvasId(),
                    fixedVersion.canvasVersionId(), 1, "thumbnail").state());
            assertEquals(CAPABILITY_NOT_READY, assertThrows(ArticleFailure.class,
                    () -> disabled.commit(actor, meta("disabled"), command)).code());

            allowed.set(false);
            assertEquals(NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> service.source(actor, firstLocation, firstReceipt.version().canvasId(),
                            firstReceipt.version().canvasVersionId())).code());
        }
    }

    private static Location location(Target target, Branch branch, String nodeId) {
        return new Location(target.scope(), target.articleId(), branch, nodeId, null);
    }

    private static DraftReceipt save(ArticleCanvasService service, TrustedActor actor, Target target,
                                     Branch branch, Position position, String type, String text) {
        var source = new Source(type, "样例画布", text, ArticleAnchors.digest(text.getBytes(StandardCharsets.UTF_8)), 1);
        return service.saveDraft(actor, meta(UUID.randomUUID().toString()),
                new SaveDraft(target.scope(), target.articleId(), branch, position, UUID.randomUUID().toString(), null, 0, source)).value();
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }
}
