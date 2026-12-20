package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore.Reference;
import com.arte.article.infrastructure.ArticleDeliveryStore;
import com.arte.article.infrastructure.ArticleDeliveryStore.Candidate;
import com.arte.article.infrastructure.ArticleDeliveryStore.Item;
import com.arte.article.infrastructure.ArticleDeliveryStore.Row;
import com.arte.article.infrastructure.ArticleDeliveryStore.Session;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.article.infrastructure.ArticleOrganizationStore.Relation;
import com.arte.article.infrastructure.ArticleSharingStore;
import com.arte.article.spi.ArticleDeliveryPolicy;
import com.arte.article.spi.ArticleReadSessionExchange.SessionToken;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.spi.workspace.TenantStore;
import com.arte.core.spi.workspace.WorkspaceStore;
import com.arte.core.utils.media.pic.StaticSvg;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.arte.article.application.ArticleCollaborationService.ref;
import static com.arte.article.application.ArticleCollaborationService.subject;
import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleCollaboration.*;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 管理公开发布、免登录分享和修订跟随。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleDeliveryService implements ArticleDeliveryPolicy {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> DELIVERY_MEDIA = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final Set<String> FOLLOW_ORIGINS = Set.of("CREATE", "COPY", "MANUAL_SAVE", "AUTO_SAVE", "RESTORE", "METADATA", "DRAFT_COMMIT");
    private final ArticleDeliveryStore store;
    private final ArticleDocumentStore articles;
    private final ArticleOrganizationStore organization;
    private final ArticleAttachmentService attachments;
    private final ArticleOrganizationCommands commands;
    private final SynchronousTransactionRunner tx;
    private final WorkspaceStore workspaces;
    private final TenantStore tenants;
    private final WorkspaceWriteGuard guard;
    private final ContainerGrantService grants;
    private final IdentityProvider identities;
    private final ArticleGovernanceService governance;

    public ArticleDeliveryService(ArticleDeliveryStore store, ArticleDocumentStore articles, ArticleOrganizationStore organization,
                                  ArticleAttachmentService attachments, ArticleOrganizationCommands commands,
                                  SynchronousTransactionRunner tx, WorkspaceStore workspaces, TenantStore tenants,
                                  WorkspaceWriteGuard guard, ContainerGrantService grants, IdentityProvider identities) {
        this(store, articles, organization, attachments, commands, tx, workspaces, tenants, guard, grants, identities, null);
    }

    public ArticleDeliveryService(ArticleDeliveryStore store, ArticleDocumentStore articles, ArticleOrganizationStore organization,
                                  ArticleAttachmentService attachments, ArticleOrganizationCommands commands,
                                  SynchronousTransactionRunner tx, WorkspaceStore workspaces, TenantStore tenants,
                                  WorkspaceWriteGuard guard, ContainerGrantService grants, IdentityProvider identities,
                                  ArticleGovernanceService governance) {
        this.store = store;
        this.articles = articles;
        this.organization = organization;
        this.attachments = attachments;
        this.commands = commands;
        this.tx = tx;
        this.workspaces = workspaces;
        this.tenants = tenants;
        this.guard = guard;
        this.grants = grants;
        this.identities = identities;
        this.governance = governance;
    }

    /**
     * 创建或更新交付后返回的回执和一次性密钥。
     *
     * @param receipt 原操作的确认回执
     * @param secret  本次交换或签发的原始分享密钥
     */
    public record Issued(CommandReceipt<Delivery> receipt, String secret) {
    }

    /**
     * 租户、工作空间和最终生效的交付规则。
     *
     * @param tenant    租户规则或是否操作租户层级
     * @param workspace 空间规则或是否操作空间层级
     * @param effective 当前实际生效的规则
     */
    public record PolicyView(Rule tenant, Rule workspace, EffectiveRules effective) {
    }

    /**
     * 创建交付前可见的文章内容和政策版本。
     *
     * @param items 本页或本次操作包含的条目
     * @param tenantPolicyVersion 本次预览使用的租户政策版本
     * @param workspacePolicyVersion 本次预览使用的空间政策版本
     */
    public record Preview(List<DeliveredArticle> items, long tenantPolicyVersion, long workspacePolicyVersion) {
    }

    @Override
    public EffectiveRules current(Scope scope) {
        return current(scope, false);
    }

    EffectiveRules current(Scope scope, boolean current) {
        return policies(scope, current).effective();
    }

    public PolicyView policy(TrustedActor actor, Scope scope) {
        return tx.readOnly(() -> {
            require(actor, scope, workspace(scope), WORKSPACE_POLICY_WRITE, false);
            return policies(scope, false);
        });
    }

    public CommandReceipt<Rule> changePolicy(TrustedActor actor, Scope scope, CommandMeta meta, boolean tenant, long expected,
                                             boolean publication, boolean follow, LinkRules links, Set<String> hosts) {
        ArticleContracts.version(expected);
        ArticleContracts.version(expected + 1);
        if (links != null && links.maxLifetime().compareTo(Duration.ofDays(365)) > 0 || hosts.size() > 50) {
            throw new IllegalArgumentException("delivery policy exceeds bounds");
        }
        Rule rule = new Rule(expected + 1, publication, follow, links, hosts);
        List<String> fields = new ArrayList<>(List.of(Boolean.toString(tenant), Long.toString(expected),
                Boolean.toString(publication), Boolean.toString(follow), Objects.toString(links, "")));
        fields.addAll(hosts.stream().sorted().toList());
        ResourceRef ref = tenant ? new ResourceRef(scope.tenantId(), TENANT, scope.tenantId()) : workspace(scope);
        Action action = tenant ? TENANT_POLICY_WRITE : WORKSPACE_POLICY_WRITE;
        return commands.execute(actor, scope, meta, "article:delivery:policy", POLICY_RESULT, Rule.class, fields,
                List.of(request(scope, ref, action)), ignored -> {
                }, operation -> {
                    Optional<Rule> previous = store.policy(scope, tenant, true);
                    expect(previous.map(Rule::version).orElse(0L) == expected);
                    if (!tenant) {
                        Rule upper = store.policy(scope, true, true).orElse(null);
                        EffectiveRules effective = EffectiveRules.intersect(upper, rule);
                        if (rule.publicPublication() != effective.publicPublication()
                                || rule.publicFollowLatest() != effective.publicFollowLatest()
                                || !Objects.equals(rule.shareLinks(), effective.shareLinks())
                                || !rule.remoteImageHosts().equals(effective.remoteImageHosts())) {
                            throw new ArticleFailure(upper == null ? TENANT_DELIVERY_POLICY_REQUIRED : DELIVERY_POLICY_EXCEEDS_TENANT);
                        }
                    }
                    expect(store.setPolicy(scope, tenant, expected, rule, previous.isPresent()));
                    commands.changed(actor, scope, "article:delivery:policy", operation, ref.resourceId(), rule.version());
                    return new Result<>(rule, rule.version());
                });
    }

    public Preview preview(TrustedActor actor, Container source, DeliveryKind kind, DeliveryMode mode,
                           Instant expiresAt, List<ItemSelection> selection) {
        validateSelection(source, mode, selection);
        return tx.readOnly(() -> {
            checkSource(actor, source, kind, false, false);
            EffectiveRules rules = deliveryRules(source.scope(), kind, mode, expiresAt, false, true);
            List<DeliveredArticle> result = new ArrayList<>();
            for (ItemSelection item : selection) {
                Item checked = checkItem(actor, source, kind, item, false);
                result.add(render(source.scope(), checked, null));
            }
            return new Preview(result, rules.tenantVersion(), rules.workspaceVersion());
        });
    }

    public List<Delivery> list(TrustedActor actor, Container source, DeliveryKind kind) {
        return tx.readOnly(() -> {
            // 归档仍允许有读取资格的用户找到交付记录，再由撤销命令检查撤销资格。
            require(actor, source.scope(), source.resource(), sourceRead(source), false);
            if (source.resource().type().equals(ARTICLE)) {
                if (!commands.allows(actor, source.scope(), source.resource(), permission(kind, false))
                        && !commands.allows(actor, source.scope(), source.resource(), permission(kind, true))) {
                    throw new ArticleFailure(NOT_FOUND);
                }
            } else {
                require(actor, source.scope(), source.resource(), source.resource().type().equals(ARTICLE_FOLDER)
                        ? ARTICLE_FOLDER_SHARE : COLLECTION_SHARE, false);
            }
            return store.list(source, kind, false).stream().map(row -> withStatus(actor, row)).toList();
        });
    }

    /**
     * 可选入本次交付的文章及其固定修订。
     *
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     * @param relationGeneration 文章成员关系的代次
     * @param title 文章标题或目标副本标题
     * @param eligible 当前是否满足处理或交付条件
     */
    public record DeliveryOption(String articleId, long revisionNo, long relationGeneration, String title,
                                 boolean eligible) {
    }

    public List<DeliveryOption> options(TrustedActor actor, Container source, DeliveryKind kind) {
        return tx.readOnly(() -> {
            checkSource(actor, source, kind, false, false);
            if (source.resource().type().equals(ARTICLE)) {
                return List.of();
            }
            Scope scope = source.scope();
            String id = source.resource().resourceId();
            List<DeliveryOption> visible = new ArrayList<>();
            for (long offset = 0; offset < 1000 && visible.size() < 100; offset += 100) {
                List<Relation> relations = source.resource().type().equals(ARTICLE_FOLDER)
                        ? organization.folderArticles(scope, id, 100, offset)
                        : organization.members(scope, id, null, false, 100, offset);
                for (Relation relation : relations) {
                    Target target = new Target(scope, relation.articleId());
                    if (!commands.allows(actor, scope, ref(target), ARTICLE_READ)) {
                        continue;
                    }
                    ArticleDocumentStore.Head head = articles.head(scope.tenantId(), relation.articleId(), false)
                            .filter(row -> row.view().scope().equals(scope)).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    long revision = head.view().revisionNo();
                    boolean eligible;
                    try {
                        checkItem(actor, source, kind, new ItemSelection(relation.articleId(), revision, relation.generation()), false);
                        eligible = true;
                    } catch (ArticleFailure | com.arte.core.exception.platform.PlatformException failure) {
                        eligible = false;
                    }
                    visible.add(new DeliveryOption(relation.articleId(), revision, relation.generation(), head.view().title(), eligible));
                    if (visible.size() == 100) {
                        break;
                    }
                }
                if (relations.size() < 100) {
                    break;
                }
            }
            return visible;
        });
    }

    public Issued create(TrustedActor actor, CommandMeta meta, Container source, DeliveryKind kind, DeliveryMode mode,
                         Instant expiresAt, String label, List<ItemSelection> selection) {
        return create(actor, meta, source, kind, mode, expiresAt, label, selection, false);
    }

    public Issued create(TrustedActor actor, CommandMeta meta, Container source, DeliveryKind kind, DeliveryMode mode,
                         Instant expiresAt, String label, List<ItemSelection> selection, boolean allowCopy) {
        if (allowCopy) requireSinglePublication(source, kind);
        validateSelection(source, mode, selection);
        String name = normalizeLabel(label);
        List<String> fields = deliveryFields(source, kind, mode, expiresAt, name, selection);
        AtomicReference<String> issued = new AtomicReference<>();
        Scope scope = source.scope();
        CommandReceipt<Delivery> receipt = commands.execute(actor, scope, meta, "article:delivery:create", DELIVERY_RESULT,
                Delivery.class, fields, List.of(request(scope, source.resource(), sourceRead(source))),
                old -> checkSource(actor, source, kind, true, false), operation -> {
                    checkSource(actor, source, kind, true, false);
                    deliveryRules(scope, kind, mode, expiresAt, true, true);
                    List<Row> existing = store.list(source, kind, true);
                    if (existing.size() >= 100 || kind == DeliveryKind.PUBLICATION && !existing.isEmpty()) {
                        throw new ArticleFailure(VERSION_CONFLICT);
                    }
                    List<Item> items = checkedItems(actor, source, kind, selection);
                    String secret = kind == DeliveryKind.LINK ? randomSecret() : null;
                    Instant now = commands.now();
                    Delivery view = new Delivery(commands.id(), source, kind, mode, "ACTIVE", 0, 1,
                            expiresAt, name, now, null, List.of(), false, allowCopy);
                    store.create(new Row(view, 0, 0, secret == null ? null : digest(secret), subject(actor),
                            mode == DeliveryMode.FOLLOW ? subject(actor) : null));
                    saveSnapshot(view, items);
                    commands.changed(actor, scope, "article:delivery:created", operation, view.id(), 0);
                    issued.set(secret);
                    return new Result<>(view, 0);
                });
        return new Issued(receipt, issued.get());
    }

    public Issued change(TrustedActor actor, CommandMeta meta, Container source, DeliveryKind kind, String id, long expected,
                         String operationKind, DeliveryMode mode, List<ItemSelection> selection, String itemId) {
        return change(actor, meta, source, kind, id, expected, operationKind, mode, selection, itemId, null);
    }

    public Issued change(TrustedActor actor, CommandMeta meta, Container source, DeliveryKind kind, String id, long expected,
                         String operationKind, DeliveryMode mode, List<ItemSelection> selection, String itemId,
                         Boolean allowCopy) {
        ArticleContracts.resourceId(id);
        ArticleContracts.version(expected);
        if (itemId != null) {
            ArticleContracts.resourceId(itemId);
        }
        String operationName = switch (operationKind) {
            case "setMode" -> "set-mode";
            case "revokeItem" -> "revoke-item";
            case "setCopy" -> "set-copy";
            case "update", "revoke", "rotate" -> operationKind;
            default -> throw new IllegalArgumentException("unknown delivery operation");
        };
        String commandType = "article:delivery:" + operationName;
        if (operationKind.equals("update")) {
            validateSelection(source, DeliveryMode.FIXED, selection);
        } else if (operationKind.equals("setMode") && mode == null) {
            throw new IllegalArgumentException("mode required");
        }
        Scope scope = source.scope();
        List<String> fields = changeFields(source, kind, id, expected, operationKind, mode, selection, itemId, allowCopy);
        AtomicReference<String> issued = new AtomicReference<>();
        boolean reducing = operationKind.equals("revoke") || operationKind.equals("revokeItem");
        AccessRequest gate = reducing ? request(scope, workspace(scope), WORKSPACE_READ)
                : request(scope, source.resource(), sourceRead(source));
        CommandReceipt<Delivery> receipt = commands.execute(actor, scope, meta, commandType,
                DELIVERY_RESULT, Delivery.class, fields, List.of(gate),
                old -> checkChangePermission(actor, source, kind, operationKind, itemId), operation -> {
                    checkChangePermission(actor, source, kind, operationKind, itemId);
                    Row old = current(source, kind, id, true);
                    Delivery prior = old.view();
                    expect(prior.version() == expected && prior.state().equals("ACTIVE"));
                    ArticleContracts.version(expected + 1);
                    long epoch = old.epoch();
                    long credential = old.credentialGeneration();
                    long generation = prior.contentGeneration();
                    String secret = old.secretDigest();
                    String follower = old.follower();
                    DeliveryMode nextMode = prior.mode();
                    String state = prior.state();
                    boolean copyAllowed = prior.allowCopy();
                    List<Item> items = null;
                    if (!reducing && !(operationKind.equals("setCopy") && Boolean.FALSE.equals(allowCopy))) {
                        DeliveryMode checkedMode = operationKind.equals("setCopy") ? DeliveryMode.FIXED
                                : mode == null ? prior.mode() : mode;
                        deliveryRules(scope, kind, checkedMode, prior.expiresAt(), true, false);
                    }
                    switch (operationKind) {
                        case "update" -> {
                            items = checkedItems(actor, source, kind, selection);
                            generation++;
                            epoch++;
                        }
                        case "setMode" -> {
                            if (mode == DeliveryMode.FOLLOW) {
                                Item item = store.items(prior).stream().filter(value -> !value.revoked()).findFirst()
                                        .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                                checkItem(actor, source, kind, new ItemSelection(item.articleId(), item.revisionNo(), item.relationGeneration()), true);
                            }
                            if (mode == DeliveryMode.FOLLOW && !source.resource().type().equals(ARTICLE)) {
                                throw new IllegalArgumentException("follow requires a single article");
                            }
                            nextMode = mode;
                            follower = mode == DeliveryMode.FOLLOW ? subject(actor) : null;
                            epoch++;
                        }
                        case "setCopy" -> copyAllowed = allowCopy;
                        case "revoke" -> {
                            state = "REVOKED";
                            credential++;
                            epoch++;
                        }
                        case "revokeItem" -> {
                            expect(!source.resource().type().equals(ARTICLE) && itemId != null && store.revokeItem(prior, itemId));
                            epoch++;
                        }
                        case "rotate" -> {
                            if (kind != DeliveryKind.LINK) {
                                throw new IllegalArgumentException("only links have credentials");
                            }
                            String replacement = randomSecret();
                            issued.set(replacement);
                            secret = digest(replacement);
                            credential++;
                            epoch++;
                        }
                        default -> throw new IllegalArgumentException("unknown delivery operation");
                    }
                    Delivery next = new Delivery(id, source, kind, nextMode, state, expected + 1, generation,
                            prior.expiresAt(), prior.label(), commands.now(), null, List.of(), false, copyAllowed);
                    expect(store.update(new Row(next, epoch, credential, secret, old.owner(), follower), expected));
                    if (items != null) {
                        saveSnapshot(next, items);
                    }
                    commands.changed(actor, scope, commandType, operation, id, next.version());
                    return new Result<>(next, next.version());
                });
        return new Issued(receipt, issued.get());
    }

    public SessionToken exchange(String id, String secret) {
        if (!validSecret(secret)) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return tx.required(() -> {
            Row row = live(id, DeliveryKind.LINK, true);
            if (!MessageDigest.isEqual(digest(secret).getBytes(StandardCharsets.US_ASCII),
                    row.secretDigest().getBytes(StandardCharsets.US_ASCII))
                    || store.items(row.view()).stream().noneMatch(item -> deliverable(row.view(), item))) {
                throw new ArticleFailure(NOT_FOUND);
            }
            Instant now = commands.now();
            Instant end = now.plusSeconds(600);
            if (row.view().expiresAt() != null && row.view().expiresAt().isBefore(end)) {
                end = row.view().expiresAt();
            }
            String token = randomSecret();
            store.session(digest(token), new Session(id, row.credentialGeneration(), end));
            return new SessionToken(token, Duration.between(now, end));
        });
    }

    public DeliveryContent content(DeliveryKind kind, String id, String token) {
        return tx.readOnly(() -> currentContent(kind, id, token));
    }

    DeliveryContent currentContent(DeliveryKind kind, String id, String token) {
        tx.requireActive();
        Row row = live(id, kind, false);
        authorizeSession(row, token);
        Delivery view = row.view();
        List<DeliveredArticle> result = currentItems(view).stream()
                .map(item -> render(view.source().scope(), item, view)).toList();
        return new DeliveryContent(id, view.contentGeneration(), result, view.allowCopy());
    }

    Scope publicCopyScope(String id) {
        ArticleContracts.resourceId(id);
        return store.get(id, false).filter(row -> row.view().kind() == DeliveryKind.PUBLICATION)
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().source().scope();
    }

    record CopySnapshot(Delivery delivery, Item item, String title, String canonical) {
    }

    CopySnapshot publicCopySnapshot(String id, long generation, String articleId) {
        tx.requireWritable();
        Delivery delivery = store.get(id, true)
                .filter(row -> row.view().kind() == DeliveryKind.PUBLICATION && row.view().state().equals("ACTIVE")
                        && row.view().allowCopy() && row.view().source().resource().type().equals(ARTICLE))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
        expect(delivery.contentGeneration() == generation && delivery.source().resource().resourceId().equals(articleId));
        Scope scope = delivery.source().scope();
        deliveryRules(scope, DeliveryKind.PUBLICATION, DeliveryMode.FIXED, null, true, false);
        Target target = new Target(scope, articleId);
        articles.head(scope.tenantId(), articleId, true).filter(head -> head.view().scope().equals(scope)
                        && head.state().equals("ACTIVE") && head.restriction().equals("UNRESTRICTED"))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        Item item = store.items(delivery, true).stream().filter(value -> value.articleId().equals(articleId) && !value.revoked())
                .findFirst().orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        var source = revision(target, item.revisionNo()).view();
        return new CopySnapshot(delivery, item, source.summary().title(), source.document().canonicalJson());
    }

    Binary copyAsset(CopySnapshot snapshot, String attachmentId) {
        return store.asset(snapshot.delivery(), snapshot.item(), attachmentId)
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    void recordPublicCopy(Target target, CopySnapshot snapshot) {
        store.recordPublicCopy(target, snapshot.delivery(), snapshot.item());
    }

    /** 公开复制只对单篇公开发布开放。 */
    public static void requireSinglePublication(Container source, DeliveryKind kind) {
        if (kind != DeliveryKind.PUBLICATION || !source.resource().type().equals(ARTICLE)) {
            throw new IllegalArgumentException("copy permission requires a single public article");
        }
    }

    List<Item> currentPublicItems(String id) {
        tx.requireActive();
        return currentItems(live(id, DeliveryKind.PUBLICATION, false).view());
    }

    private List<Item> currentItems(Delivery view) {
        List<Item> result = store.items(view).stream().filter(item -> deliverable(view, item)).toList();
        if (result.isEmpty()) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return result;
    }

    public Binary publicAttachment(DeliveryKind kind, String id, String token, long generation, String articleId, String attachmentId) {
        return tx.readOnly(() -> {
            Row row = live(id, kind, false);
            authorizeSession(row, token);
            Delivery delivery = row.view();
            expect(delivery.contentGeneration() == generation);
            Item item = store.items(delivery).stream().filter(value -> value.articleId().equals(articleId) && deliverable(delivery, value))
                    .findFirst().orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            return store.asset(delivery, item, attachmentId).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        });
    }

    public void processCandidates() {
        List<Candidate> candidates = tx.readOnly(store::pending);
        for (Candidate candidate : candidates) {
            try {
                process(candidate);
            } catch (ArticleFailure | com.arte.core.exception.platform.PlatformException failure) {
                complete(candidate, "NEEDS_CONFIRMATION");
            } catch (RuntimeException failure) {
                complete(candidate, "FAILED");
            }
        }
    }

    /** 判断正式修订是否允许无需人工确认地进入跟随快照。 */
    public static boolean isFollowOrigin(String origin) {
        return FOLLOW_ORIGINS.contains(origin);
    }

    private void process(Candidate candidate) {
        Row snapshot = tx.readOnly(() -> store.get(candidate.deliveryId(), false)).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        Delivery view = snapshot.view();
        if (snapshot.follower() == null || view.mode() != DeliveryMode.FOLLOW || !view.state().equals("ACTIVE")
                || snapshot.epoch() != candidate.epoch()) {
            complete(candidate, "CANCELLED");
            return;
        }
        Target target = new Target(view.source().scope(), view.source().resource().resourceId());
        List<ArticleReadData.RevisionData> interval = tx.readOnly(() -> {
            Item prior = store.items(view).stream().filter(item -> !item.revoked()).findFirst()
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            if (candidate.revisionNo() <= prior.revisionNo() || candidate.revisionNo() - prior.revisionNo() > 100) {
                throw new ArticleFailure(VERSION_CONFLICT);
            }
            List<ArticleReadData.RevisionData> revisions = new ArrayList<>();
            for (long revision = prior.revisionNo() + 1; revision <= candidate.revisionNo(); revision++) {
                revisions.add(revision(target, revision));
            }
            return revisions;
        });
        TrustedActor follower = currentActor(snapshot.follower(), false);
        List<String> submitters = interval.stream().map(revision -> revision.view().summary().createdBy()).distinct().toList();
        tx.required(() -> {
            grants.prepareSubjects(follower, submitters);
            return guard.inCurrentTransaction(follower, List.of(request(target.scope(), ref(target), ARTICLE_READ)), () -> {
                Row locked = current(view.source(), view.kind(), view.id(), true);
                Candidate live = store.candidate(view.id(), true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                expect(live.equals(candidate) && locked.epoch() == candidate.epoch() && locked.view().version() == view.version()
                        && locked.view().state().equals("ACTIVE") && locked.view().mode() == DeliveryMode.FOLLOW);
                deliveryRules(target.scope(), view.kind(), DeliveryMode.FOLLOW, view.expiresAt(), true, false);
                checkSource(follower, view.source(), view.kind(), true, false);
                Item item = checkItem(follower, view.source(), view.kind(), new ItemSelection(target.articleId(), candidate.revisionNo(), null), true);
                for (ArticleReadData.RevisionData revision : interval) {
                    if (!isFollowOrigin(revision.view().summary().origin())) {
                        throw new ArticleFailure(ACCESS_DENIED);
                    }
                }
                for (String submitter : submitters) {
                    TrustedActor contributor = currentActor(submitter, true);
                    checkItem(contributor, view.source(), view.kind(), new ItemSelection(target.articleId(), candidate.revisionNo(), null), true);
                }
                Delivery next = new Delivery(view.id(), view.source(), view.kind(), view.mode(), view.state(), view.version() + 1,
                        view.contentGeneration() + 1, view.expiresAt(), view.label(), commands.now(), null, List.of(), false, view.allowCopy());
                saveSnapshot(next, List.of(item));
                expect(store.update(new Row(next, locked.epoch(), locked.credentialGeneration(), locked.secretDigest(),
                        locked.owner(), locked.follower()), view.version()));
                store.finish(live, "APPLIED", commands.now());
                commands.changed(follower, target.scope(), "article:delivery:followed", commands.id(), view.id(), next.version());
                return null;
            });
        });
    }

    private void complete(Candidate candidate, String state) {
        tx.required(() -> {
            store.finish(candidate, state, commands.now());
            return null;
        });
    }

    private Delivery withStatus(TrustedActor actor, Row row) {
        Delivery delivery = row.view();
        String state = store.candidate(delivery.id(), false)
                .filter(candidate -> delivery.mode() == DeliveryMode.FOLLOW && candidate.epoch() == row.epoch())
                .map(Candidate::state).orElse(null);
        boolean active = delivery.state().equals("ACTIVE");
        if (active && delivery.expiresAt() != null && !delivery.expiresAt().isAfter(commands.now())) {
            state = "EXPIRED";
            active = false;
        }
        Scope scope = delivery.source().scope();
        List<DeliveredItemStatus> items = new ArrayList<>();
        boolean changed = false;
        for (Item item : store.items(delivery)) {
            Target target = new Target(scope, item.articleId());
            if (commands.allows(actor, scope, ref(target), ARTICLE_READ)) {
                boolean valid = active && deliverable(delivery, item);
                items.add(new DeliveredItemStatus(item.articleId(), item.revisionNo(),
                        revision(target, item.revisionNo()).view().summary().title(), valid));
                changed |= valid && articles.head(scope.tenantId(), item.articleId(), false)
                        .filter(head -> head.view().revisionNo() > item.revisionNo()).isPresent();
            }
        }
        return new Delivery(delivery.id(), delivery.source(), delivery.kind(), delivery.mode(), delivery.state(),
                delivery.version(), delivery.contentGeneration(), delivery.expiresAt(), delivery.label(), delivery.updatedAt(), state,
                items, changed, delivery.allowCopy());
    }

    private TrustedActor currentActor(String subject, boolean current) {
        Principal principal = (current ? identities.findCurrentBySubjectId(subject) : identities.findBySubjectId(subject))
                .filter(value -> value.subjectId().equals(subject)).orElseThrow(() -> new ArticleFailure(ACCESS_DENIED));
        return new TrustedActor(principal, commands.now());
    }

    private Row live(String id, DeliveryKind kind, boolean current) {
        ArticleContracts.resourceId(id);
        Row row = store.get(id, current).filter(value -> value.view().kind() == kind && value.view().state().equals("ACTIVE"))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        Delivery delivery = row.view();
        deliveryRules(delivery.source().scope(), kind, DeliveryMode.FIXED, delivery.expiresAt(), false, false);
        if (!sourceActive(delivery.source())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return row;
    }

    private void authorizeSession(Row row, String token) {
        if (row.view().kind() == DeliveryKind.PUBLICATION) {
            return;
        }
        if (!validSecret(token) || store.session(digest(token), row.view().id())
                .filter(session -> session.expiresAt().isAfter(commands.now())
                        && session.credentialGeneration() == row.credentialGeneration()).isEmpty()) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    private boolean sourceActive(Container container) {
        Scope scope = container.scope();
        String id = container.resource().resourceId();
        if (container.resource().type().equals(ARTICLE)) {
            return articles.head(scope.tenantId(), id, false).filter(row -> row.view().scope().equals(scope)
                    && row.state().equals("ACTIVE") && row.restriction().equals("UNRESTRICTED")).isPresent();
        }
        if (container.resource().type().equals(ARTICLE_FOLDER)) {
            return organization.folder(scope, id, false).filter(row -> row.state().equals("ACTIVE")).isPresent();
        }
        return organization.collection(scope.tenantId(), id, false)
                .filter(row -> row.view().scope().equals(scope) && row.state().equals("ACTIVE")).isPresent();
    }

    private boolean deliverable(Delivery delivery, Item item) {
        Scope scope = delivery.source().scope();
        if (item.revoked() || articles.head(scope.tenantId(), item.articleId(), false)
                .filter(row -> row.view().scope().equals(scope) && row.state().equals("ACTIVE")
                        && row.restriction().equals("UNRESTRICTED")).isEmpty()) {
            return false;
        }
        return item.relationGeneration() == null || ArticleSharingStore.relation(organization, delivery.source(),
                item.articleId(), false).filter(generation -> generation.equals(item.relationGeneration())).isPresent();
    }

    private void checkChangePermission(TrustedActor actor, Container source, DeliveryKind kind, String operation, String item) {
        if (operation.equals("revokeItem") && item != null) {
            require(actor, source.scope(), ref(new Target(source.scope(), item)), permission(kind, true), true);
        } else {
            checkSource(actor, source, kind, true, operation.equals("revoke"));
        }
    }

    private void checkSource(TrustedActor actor, Container source, DeliveryKind kind, boolean current, boolean reducing) {
        Scope scope = source.scope();
        if (source.resource().type().equals(ARTICLE)) {
            require(actor, scope, source.resource(), permission(kind, reducing), current);
        } else if (reducing) {
            grants.requireShareReduction(actor, scope, source.resource());
        } else {
            require(actor, scope, source.resource(), sourceRead(source), current);
            require(actor, scope, source.resource(), source.resource().type().equals(ARTICLE_FOLDER)
                    ? ARTICLE_FOLDER_SHARE : COLLECTION_SHARE, current);
        }
    }

    private List<Item> checkedItems(TrustedActor actor, Container source, DeliveryKind kind, List<ItemSelection> selection) {
        List<Item> items = new ArrayList<>();
        for (ItemSelection item : selection) {
            items.add(checkItem(actor, source, kind, item, true));
        }
        return items;
    }

    private Item checkItem(TrustedActor actor, Container source, DeliveryKind kind, ItemSelection item, boolean current) {
        Target target = new Target(source.scope(), item.articleId());
        for (Action action : List.of(ARTICLE_READ, ARTICLE_EXPORT, permission(kind, false))) {
            require(actor, target.scope(), ref(target), action, current);
        }
        ArticleDocumentStore.Head head = articles.head(target.scope().tenantId(), target.articleId(), current)
                .filter(row -> row.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (!head.state().equals("ACTIVE") || !head.restriction().equals("UNRESTRICTED")) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
        if (!source.resource().type().equals(ARTICLE)) {
            expect(ArticleSharingStore.relation(organization, source, item.articleId(), current)
                    .filter(generation -> generation.equals(item.relationGeneration())).isPresent());
        }
        ArticleReadData.RevisionData revision = revision(target, item.revisionNo());
        if (governance != null && kind == DeliveryKind.PUBLICATION) {
            governance.requirePublicReview(target, item.revisionNo(), current);
        }
        validatePublicContent(revision.view().document().canonicalJson());
        return new Item(item.articleId(), item.revisionNo(), item.relationGeneration(), false);
    }

    private void saveSnapshot(Delivery delivery, List<Item> items) {
        long total = 0;
        for (int index = 0; index < items.size(); index++) {
            Item item = items.get(index);
            store.item(delivery, item, index);
            Target target = new Target(delivery.source().scope(), item.articleId());
            String canonical = revision(target, item.revisionNo()).view().document().canonicalJson();
            List<String> ids = ArticleAttachmentService.references(canonical).stream().map(Reference::attachmentId).distinct().toList();
            for (String id : ids) {
                Binary original = attachments.requireReference(target, id, item.revisionNo(), null);
                Binary derivative = raster(original);
                total += derivative.bytes().length;
                requireDerivativeBudget(total);
                store.asset(delivery, item, id, derivative);
            }
        }
    }

    /** 校验一个交付快照中派生图的总字节数。 */
    public static void requireDerivativeBudget(long total) {
        if (total > ArticleAttachmentService.MAX_PACKAGED_IMAGE_BYTES) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
    }

    /** 将允许外发的原始图像编码为交付派生图。 */
    public static Binary raster(Binary original) {
        if (StaticSvg.MEDIA_TYPE.equals(original.mediaType())) {
            return ArticleSvg.raster(original);
        }
        if (!DELIVERY_MEDIA.contains(original.mediaType())) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(original.bytes()));
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            if (image == null || !ImageIO.write(image, "png", encoded)) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
            return new Binary("article-image.png", "image/png", encoded.toByteArray());
        } catch (IOException failure) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    private DeliveredArticle render(Scope scope, Item item, Delivery delivery) {
        Target target = new Target(scope, item.articleId());
        ArticleReadData.RevisionData revision = revision(target, item.revisionNo());
        String canonical = revision.view().document().canonicalJson();
        List<String> manifest = delivery == null
                ? ArticleAttachmentService.references(canonical).stream().map(Reference::attachmentId).distinct().toList()
                : store.assets(delivery, item);
        return new DeliveredArticle(item.articleId(), item.revisionNo(), revision.view().summary().title(),
                articles.head(scope.tenantId(), item.articleId(), false).orElseThrow().view().author(), canonical, manifest);
    }

    /** 检查固定修订能否进入公开发布或匿名分享。 */
    public static void validatePublicContent(String canonical) {
        validatePublicContent(JSON.readTree(canonical));
    }

    private static void validatePublicContent(JsonNode node) {
        String type = node.path("type").asString("");
        if ("canvasBlock".equals(type)) throw new ArticleFailure(CANVAS_PUBLIC_UNAVAILABLE);
        if (Set.of("youtube", "audio", "video", "fileAttachment").contains(type)
                || type.equals("image") && node.path("attrs").path("attachmentId").asString(null) == null) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
        for (JsonNode child : node.path("content")) {
            validatePublicContent(child);
        }
    }

    private EffectiveRules deliveryRules(Scope scope, DeliveryKind kind, DeliveryMode mode, Instant expiresAt,
                                         boolean current, boolean starting) {
        WorkspaceStateEnum state = (current ? workspaces.lock(scope) : workspaces.find(scope)).map(row -> row.state()).orElse(null);
        boolean reading = !starting && mode == DeliveryMode.FIXED;
        if ((state != WorkspaceStateEnum.ACTIVE && !(reading && state == WorkspaceStateEnum.ARCHIVED)) || (current ? tenants.lock(scope.tenantId()) : tenants.find(scope.tenantId())).filter(row -> row.state() == TenantStateEnum.ACTIVE).isEmpty()) {
            throw new ArticleFailure(NOT_FOUND);
        }
        PolicyView policy = policies(scope, current);
        requireDeliveryRules(policy, kind, mode, expiresAt, commands.now(), starting);
        return policy.effective();
    }

    /** 在已复核的两级交付政策下检查通道、模式和到期时间。 */
    public static void requireDeliveryRules(PolicyView policy, DeliveryKind kind, DeliveryMode mode, Instant expiresAt,
                                            Instant now, boolean starting) {
        EffectiveRules rules = policy.effective();
        if (kind == DeliveryKind.PUBLICATION) {
            if (expiresAt == null && mode == DeliveryMode.FOLLOW && !rules.publicFollowLatest()) {
                boolean tenantDenied = policy.tenant() == null || !policy.tenant().publicFollowLatest();
                boolean workspaceDenied = policy.workspace() == null || !policy.workspace().publicFollowLatest();
                if (tenantDenied && workspaceDenied) {
                    throw new ArticleFailure(TENANT_AND_WORKSPACE_PUBLICATION_FOLLOW_DENIED);
                }
                throw new ArticleFailure(tenantDenied ? TENANT_PUBLICATION_FOLLOW_DENIED : WORKSPACE_PUBLICATION_FOLLOW_DENIED);
            }
            if (expiresAt != null || !rules.publicPublication()) {
                throw new ArticleFailure(ACCESS_DENIED);
            }
        } else {
            LinkRules links = rules.shareLinks();
            if (links == null || mode == DeliveryMode.FOLLOW && !links.followLatest()
                    || expiresAt == null && !links.allowNoExpiry()
                    || expiresAt != null && (!expiresAt.isAfter(now) || starting && expiresAt.isAfter(now.plus(links.maxLifetime())))) {
                throw new ArticleFailure(NOT_FOUND);
            }
        }
    }

    private PolicyView policies(Scope scope, boolean current) {
        Rule tenant = store.policy(scope, true, current).orElse(null);
        Rule workspace = store.policy(scope, false, current).orElse(null);
        return new PolicyView(tenant, workspace, EffectiveRules.intersect(tenant, workspace));
    }

    private ArticleReadData.RevisionData revision(Target target, long version) {
        return articles.revision(target, version).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private Row current(Container source, DeliveryKind kind, String id, boolean lock) {
        return store.get(id, lock).filter(value -> value.view().source().equals(source) && value.view().kind() == kind)
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private void require(TrustedActor actor, Scope scope, ResourceRef resource, Action action, boolean current) {
        if (current) {
            commands.requireCurrent(actor, scope, resource, action);
        } else if (!commands.allows(actor, scope, resource, action)) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    private static Action sourceRead(Container source) {
        if (source.resource().type().equals(ARTICLE)) {
            return ARTICLE_READ;
        }
        if (source.resource().type().equals(ARTICLE_FOLDER)) {
            return ARTICLE_FOLDER_READ;
        }
        if (source.resource().type().equals(COLLECTION)) {
            return COLLECTION_READ;
        }
        throw new IllegalArgumentException("invalid delivery source");
    }

    private static Action permission(DeliveryKind kind, boolean reducing) {
        return kind == DeliveryKind.LINK ? reducing ? ARTICLE_LINK_REVOKE : ARTICLE_LINK_CREATE
                : reducing ? ARTICLE_WITHDRAW : ARTICLE_PUBLISH;
    }

    private static ResourceRef workspace(Scope scope) {
        return new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
    }

    /** 校验单篇、目录或集合的固定修订选择。 */
    public static void validateSelection(Container source, DeliveryMode mode, List<ItemSelection> selection) {
        sourceRead(source);
        boolean single = source.resource().type().equals(ARTICLE);
        if (mode == null || selection.isEmpty() || selection.size() > 30
                || selection.stream().map(ItemSelection::articleId).distinct().count() != selection.size()
                || !single && mode == DeliveryMode.FOLLOW
                || single && (selection.size() != 1 || !selection.getFirst().articleId().equals(source.resource().resourceId())
                || selection.getFirst().relationGeneration() != null)
                || !single && selection.stream().anyMatch(item -> item.relationGeneration() == null)) {
            throw new IllegalArgumentException("invalid fixed delivery selection");
        }
    }

    /** 交付修改命令原有的幂等摘要字段顺序。 */
    public static List<String> changeFields(Container source, DeliveryKind kind, String id, long expected, String operation,
                                             DeliveryMode mode, List<ItemSelection> selection, String itemId, Boolean allowCopy) {
        List<String> fields = new ArrayList<>(deliveryFields(source, kind, mode, null, "", selection));
        fields.addAll(Arrays.asList(id, Long.toString(expected), operation, itemId));
        if ("setCopy".equals(operation)) {
            requireSinglePublication(source, kind);
            fields.add(Objects.requireNonNull(allowCopy, "copy permission required").toString());
        }
        return fields;
    }

    /** 规范化交付标签并沿用原有长度限制。 */
    public static String normalizeLabel(String label) {
        String name = label == null ? "" : label.strip();
        if (name.length() > 160) throw new IllegalArgumentException("invalid delivery label");
        return name;
    }

    /** 交付创建命令原有的幂等摘要字段顺序。 */
    public static List<String> deliveryFields(Container source, DeliveryKind kind, DeliveryMode mode, Instant expires,
                                               String label, List<ItemSelection> selection) {
        List<String> fields = new ArrayList<>(Arrays.asList(source.resource().type().value(), source.resource().resourceId(),
                kind.name(), Objects.toString(mode, null), Objects.toString(expires, null), label));
        for (ItemSelection item : selection) {
            fields.addAll(Arrays.asList(item.articleId(), Long.toString(item.revisionNo()), Objects.toString(item.relationGeneration(), null)));
        }
        return fields;
    }

    public static String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static boolean validSecret(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{43}");
    }

    public static String digest(String value) {
        return ArticleAnchors.digest(value.getBytes(StandardCharsets.US_ASCII));
    }
}
