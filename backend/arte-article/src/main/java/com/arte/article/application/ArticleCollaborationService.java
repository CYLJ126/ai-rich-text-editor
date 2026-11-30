package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCollaborationStore;
import com.arte.article.infrastructure.ArticleDeliveryStore;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.platform.SynchronousTransactionRunner;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleCollaboration.*;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 处理文章批注、回复及回收恢复。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleCollaborationService {

    private final ArticleCollaborationStore store;
    private final ArticleDocumentStore articles;
    private final ArticleOrganizationStore organization;
    private final ArticleDeliveryStore deliveries;
    private final ArticleOrganizationCommands commands;
    private final ContainerGrantService grants;
    private final SynchronousTransactionRunner transactions;
    private final ArticleGovernanceService governance;

    public ArticleCollaborationService(ArticleCollaborationStore store, ArticleDocumentStore articles,
                                       ArticleOrganizationStore organization, ArticleDeliveryStore deliveries,
                                       ArticleOrganizationCommands commands, ContainerGrantService grants,
                                       SynchronousTransactionRunner transactions) {
        this(store, articles, organization, deliveries, commands, grants, transactions, null);
    }

    public ArticleCollaborationService(ArticleCollaborationStore store, ArticleDocumentStore articles,
                                       ArticleOrganizationStore organization, ArticleDeliveryStore deliveries,
                                       ArticleOrganizationCommands commands, ContainerGrantService grants,
                                       SynchronousTransactionRunner transactions, ArticleGovernanceService governance) {
        this.store = store;
        this.articles = articles;
        this.organization = organization;
        this.deliveries = deliveries;
        this.commands = commands;
        this.grants = grants;
        this.transactions = transactions;
        this.governance = governance;
    }

    public List<Discussion> threads(TrustedActor actor, Target target, PageQuery page) {
        return threads(actor, target, page, null);
    }

    public List<Discussion> threads(TrustedActor actor, Target target, PageQuery page, String selectedThreadId) {
        return transactions.readOnly(() -> {
            requireRead(actor, target);
            long revisionNo = head(target, false).view().revisionNo();
            var document = ArticleAnchors.document(revision(target, revisionNo).view().document().canonicalJson());
            List<ThreadView> threads = selectedThreadId == null
                    ? store.threads(target, (int) page.size(), (page.current() - 1) * page.size())
                    : List.of(thread(target, selectedThreadId, false));
            return threads.stream().map(thread -> {
                List<Integer> valid = ArticleAnchors.validSegments(thread.anchor(), document);
                return new Discussion(new ThreadView(thread.id(), target, thread.anchor(), thread.creator(),
                        thread.state(), valid.size() != thread.anchor().additionalSegments().size() + 1,
                        thread.version(), thread.createdAt()), store.comments(target, thread.id(), 50, 0), revisionNo, valid);
            }).toList();
        });
    }

    public List<Comment> replies(TrustedActor actor, Target target, String threadId, PageQuery page) {
        return transactions.readOnly(() -> {
            requireRead(actor, target);
            thread(target, threadId, false);
            return store.comments(target, threadId, (int) page.size(), (page.current() - 1) * page.size());
        });
    }

    public CommandReceipt<ThreadView> create(TrustedActor actor, Target target, CommandMeta meta, Anchor anchor, String body) {
        String text = commentBody(body);
        List<String> fields = new ArrayList<>(List.of(text));
        fields.addAll(anchorFields(anchor));
        return commentCommand(actor, target, meta, "article:comment:create", THREAD_RESULT, ThreadView.class, fields,
                previous -> thread(target, previous.id(), true), operation -> {
                    validateAnchor(target, anchor);
                    Instant now = commands.now();
                    ThreadView thread = new ThreadView(commands.id(), target, anchor, subject(actor), "OPEN", false, 0, now);
                    store.insertThread(thread);
                    store.insertComment(target, new Comment(commands.id(), thread.id(), subject(actor), text, "ACTIVE", 0, now, now));
                    if (governance != null) {
                        governance.commentPosted(actor, target, thread.id(), null, text, operation);
                    }
                    store.notice(target, now);
                    commands.changed(actor, target.scope(), "article:comment:created", operation, target.articleId(), 0);
                    return new Result<>(thread, 0);
                });
    }

    public CommandReceipt<Comment> reply(TrustedActor actor, Target target, CommandMeta meta, String id, long expected, String body) {
        String text = commentBody(body);
        ArticleContracts.version(expected);
        return commentCommand(actor, target, meta, "article:comment:reply", COMMENT_RESULT, Comment.class,
                List.of(id, Long.toString(expected), text), previous -> thread(target, id, true), operation -> {
                    ThreadView old = thread(target, id, true);
                    expect(old.version() == expected && old.state().equals("OPEN"));
                    Instant now = commands.now();
                    Comment value = new Comment(commands.id(), id, subject(actor), text, "ACTIVE", 0, now, now);
                    store.insertComment(target, value);
                    if (governance != null) {
                        governance.commentPosted(actor, target, id, old.creator(), text, operation);
                    }
                    bumpThread(old, old.anchor(), old.state());
                    store.notice(target, commands.now());
                    commands.changed(actor, target.scope(), "article:comment:replied", operation, target.articleId(), expected + 1);
                    return new Result<>(value, 0);
                });
    }

    public CommandReceipt<Comment> edit(TrustedActor actor, Target target, CommandMeta meta, String threadId, String commentId,
                                        long expected, String body, boolean delete) {
        String text = delete ? "" : commentBody(body);
        ArticleContracts.version(expected);
        ArticleContracts.resourceId(commentId);
        ArticleContracts.resourceId(threadId);
        String action = delete ? "article:comment:delete" : "article:comment:edit";
        return commands.execute(actor, target.scope(), meta, action, COMMENT_RESULT, Comment.class,
                List.of(target.articleId(), threadId, commentId, Long.toString(expected), text),
                List.of(request(target.scope(), ref(target), ARTICLE_READ)), old -> {
                    thread(target, threadId, true);
                    commentPermission(actor, target, old, delete);
                },
                operation -> {
                    thread(target, threadId, true);
                    Comment old = store.comment(target, threadId, commentId).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    commentPermission(actor, target, old, delete);
                    expect(old.version() == expected && old.state().equals("ACTIVE"));
                    ArticleContracts.version(expected + 1);
                    Comment next = new Comment(old.id(), old.threadId(), old.author(), text, delete ? "DELETED" : "ACTIVE",
                            expected + 1, old.createdAt(), commands.now());
                    expect(store.updateComment(target, next, expected));
                    store.notice(target, commands.now());
                    commands.changed(actor, target.scope(), action, operation, target.articleId(), next.version());
                    return new Result<>(next, next.version());
                });
    }

    public CommandReceipt<ThreadView> transition(TrustedActor actor, Target target, CommandMeta meta, String id,
                                                 long expected, String kind, Anchor anchor) {
        ArticleContracts.version(expected);
        ArticleContracts.resourceId(id);
        String state = switch (kind) {
            case "resolve" -> "RESOLVED";
            case "reopen" -> "OPEN";
            case "reanchor" -> null;
            case "deleteThread" -> "DELETED";
            default -> throw new IllegalArgumentException("unknown thread operation");
        };
        List<String> fields = new ArrayList<>(List.of(target.articleId(), id, Long.toString(expected)));
        if (anchor != null) {
            fields.addAll(anchorFields(anchor));
        }
        String action = "article:thread:" + (kind.equals("deleteThread") ? "delete" : kind);
        return commands.execute(actor, target.scope(), meta, action, THREAD_RESULT, ThreadView.class, fields,
                List.of(request(target.scope(), ref(target), ARTICLE_READ)),
                previous -> {
                    if (!"DELETED".equals(state)) {
                        thread(target, id, true);
                    }
                    threadPermission(actor, target, previous);
                }, operation -> {
                    ThreadView old = thread(target, id, true);
                    threadPermission(actor, target, old);
                    expect(old.version() == expected);
                    Anchor nextAnchor = old.anchor();
                    if (state == null) {
                        nextAnchor = Objects.requireNonNull(anchor, "anchor");
                        validateAnchor(target, nextAnchor);
                    }
                    ThreadView next = bumpThread(old, nextAnchor, state == null ? old.state() : state);
                    store.notice(target, commands.now());
                    commands.changed(actor, target.scope(), action, operation, target.articleId(), next.version());
                    return new Result<>(next, next.version());
                });
    }

    public List<Summary> trash(TrustedActor actor, Scope scope, PageQuery page) {
        return transactions.readOnly(() -> {
            List<Summary> visible = new ArrayList<>();
            String after = "";
            long start = (page.current() - 1) * page.size();
            long count = 0;
            while (visible.size() < page.size()) {
                List<ArticleDocumentStore.Head> rows = store.trashed(scope, after, 100, articles);
                if (rows.isEmpty()) {
                    break;
                }
                for (ArticleDocumentStore.Head row : rows) {
                    Summary item = row.view();
                    after = item.articleId();
                    if (commands.allows(actor, scope, ref(new Target(scope, item.articleId())), ARTICLE_RESTORE)
                            && count++ >= start) {
                        visible.add(item);
                        if (visible.size() == page.size()) {
                            break;
                        }
                    }
                }
            }
            return visible;
        });
    }

    /**
     * 回收站中可查看的文章及其回收状态。
     *
     * @param articleId       文章标识
     * @param expectedVersion 调用方预期的资源版本
     */
    public record TrashItem(String articleId, long expectedVersion) {
        public TrashItem {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(expectedVersion);
        }
    }

    public CommandReceipt<LifecycleBatch> trash(TrustedActor actor, Scope scope, CommandMeta meta, List<TrashItem> items) {
        if (items.isEmpty() || items.size() > 50 || items.stream().map(TrashItem::articleId).distinct().count() != items.size()) {
            throw new IllegalArgumentException("invalid trash selection");
        }
        List<String> fields = new ArrayList<>();
        for (TrashItem item : items) {
            fields.addAll(List.of(item.articleId(), Long.toString(item.expectedVersion())));
        }
        ResourceRef workspace = new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
        return commands.execute(actor, scope, meta, "article:trash", TRASH_BATCH_RESULT, LifecycleBatch.class, fields,
                List.of(request(scope, workspace, WORKSPACE_READ)), old -> {
                    for (Lifecycle item : old.articles()) {
                        commands.requireCurrent(actor, scope, ref(item.target()), ARTICLE_RESTORE);
                    }
                }, operation -> {
                    List<Lifecycle> results = new ArrayList<>();
                    for (TrashItem item : items) {
                        Target target = new Target(scope, item.articleId());
                        commands.requireCurrent(actor, scope, ref(target), ARTICLE_DELETE);
                        ArticleContracts.version(item.expectedVersion() + 1);
                        expect(store.lifecycle(target, "ACTIVE", "TRASHED", item.expectedVersion(), subject(actor), commands.now()));
                        deliveries.revokeArticle(target, commands.now());
                        grants.sourceChanged(actor, scope, ref(target), operation);
                        commands.changed(actor, scope, "article:trashed", operation, target.articleId(), item.expectedVersion() + 1);
                        results.add(new Lifecycle(target, "TRASHED", item.expectedVersion() + 1));
                    }
                    return new Result<>(new LifecycleBatch(List.copyOf(results)), 0);
                });
    }

    public CommandReceipt<Lifecycle> restore(TrustedActor actor, Target target, CommandMeta meta, long expected, String folderId) {
        ArticleContracts.version(expected);
        Scope scope = target.scope();
        ResourceRef workspace = new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
        return commands.execute(actor, scope, meta, "article:restore", TRASH_RESULT, Lifecycle.class,
                Arrays.asList(target.articleId(), Long.toString(expected), folderId),
                List.of(request(scope, workspace, WORKSPACE_READ)), old -> commands.requireCurrent(actor, scope, ref(target), ARTICLE_READ),
                operation -> {
                    commands.requireCurrent(actor, scope, ref(target), ARTICLE_RESTORE);
                    if (folderId != null) {
                        ArticleContracts.resourceId(folderId);
                        ResourceRef folder = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, folderId);
                        commands.requireCurrent(actor, scope, folder, ARTICLE_FOLDER_READ);
                        commands.requireCurrent(actor, scope, folder, ARTICLE_FOLDER_EDIT);
                    }
                    ArticleContracts.version(expected + 1);
                    expect(store.lifecycle(target, "TRASHED", "ACTIVE", expected, subject(actor), commands.now()));
                    Position old = organization.position(target, true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    if (!Objects.equals(folderId, old.folderId())) {
                        expect(organization.move(target, new Position(target.articleId(), folderId, 0, old.version() + 1),
                                old.version(), commands.now()));
                        organization.advanceFolderGeneration(target);
                        if (old.folderId() != null) {
                            organization.advanceFolder(scope, old.folderId());
                        }
                        if (folderId != null) {
                            organization.advanceFolder(scope, folderId);
                        }
                    }
                    grants.sourceChanged(actor, scope, ref(target), operation);
                    commands.changed(actor, scope, "article:restored", operation, target.articleId(), expected + 1);
                    return new Result<>(new Lifecycle(target, "ACTIVE", expected + 1), expected + 1);
                });
    }

    private <T> CommandReceipt<T> commentCommand(TrustedActor actor, Target target, CommandMeta meta, String action,
                                                 String schema, Class<T> type, List<String> fields,
                                                 Consumer<T> replay, Function<String, Result<T>> work) {
        List<String> digest = new ArrayList<>(List.of(target.articleId()));
        digest.addAll(fields);
        return commands.execute(actor, target.scope(), meta, action, schema, type, digest,
                List.of(request(target.scope(), ref(target), ARTICLE_READ), request(target.scope(), ref(target), ARTICLE_COMMENT)),
                replay, work);
    }

    private void threadPermission(TrustedActor actor, Target target, ThreadView thread) {
        Action action = thread.creator().equals(subject(actor)) ? ARTICLE_COMMENT : ARTICLE_EDIT;
        commands.requireCurrent(actor, target.scope(), ref(target), action);
    }

    private void commentPermission(TrustedActor actor, Target target, Comment comment, boolean delete) {
        if (comment.author().equals(subject(actor))) {
            commands.requireCurrent(actor, target.scope(), ref(target), ARTICLE_COMMENT);
        } else if (delete) {
            commands.requireCurrent(actor, target.scope(), ref(target), ARTICLE_EDIT);
        } else {
            throw new ArticleFailure(ACCESS_DENIED);
        }
    }

    private ThreadView bumpThread(ThreadView old, Anchor anchor, String state) {
        ArticleContracts.version(old.version() + 1);
        ThreadView next = new ThreadView(old.id(), old.target(), anchor, old.creator(), state, false,
                old.version() + 1, old.createdAt());
        expect(store.updateThread(next, old.version()));
        return next;
    }

    private ThreadView thread(Target target, String id, boolean current) {
        ArticleContracts.resourceId(id);
        return store.thread(target, id, current).filter(value -> !value.state().equals("DELETED"))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private void validateAnchor(Target target, Anchor anchor) {
        if (head(target, true).view().revisionNo() != anchor.revisionNo()
                || !ArticleAnchors.matches(anchor, revision(target, anchor.revisionNo()).view().document().canonicalJson())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
    }

    private ArticleDocumentStore.Head head(Target target, boolean current) {
        return articles.head(target.scope().tenantId(), target.articleId(), current)
                .filter(row -> row.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private ArticleReadData.RevisionData revision(Target target, long revision) {
        return articles.revision(target, revision).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private void requireRead(TrustedActor actor, Target target) {
        if (!commands.allows(actor, target.scope(), ref(target), ARTICLE_READ)) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    public static List<String> anchorFields(Anchor anchor) {
        Objects.requireNonNull(anchor);
        var fields = new ArrayList<String>();
        fields.add(Long.toString(anchor.revisionNo()));
        for (AnchorSegment segment : anchor.segments()) {
            fields.addAll(List.of(segment.nodeId(), Integer.toString(segment.start()), Integer.toString(segment.end()),
                    segment.selectedTextDigest()));
        }
        return fields;
    }

    public static String commentBody(String input) {
        if (input == null || input.isBlank() || input.length() > 8000) {
            throw new IllegalArgumentException("comment length must be 1..8000");
        }
        return input.strip();
    }

    static ResourceRef ref(Target target) {
        return new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
    }

    static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }
}
