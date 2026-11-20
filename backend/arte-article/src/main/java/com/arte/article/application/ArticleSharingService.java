package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization;
import com.arte.article.contract.ArticleOrganization.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.article.infrastructure.ArticleOrganizationStore.Relation;
import com.arte.article.infrastructure.ArticleSharingStore;
import com.arte.article.infrastructure.ArticleSharingStore.Job;
import com.arte.article.infrastructure.ArticleSharingStore.Source;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Instant;
import java.util.*;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 管理目录和集合的共享规则及后台授权任务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public final class ArticleSharingService {

    private static final Logger LOG = LoggerFactory.getLogger(ArticleSharingService.class);
    private static final Set<PlatformErrorCodeEnum> ITEM_DENIALS = Set.of(PlatformErrorCodeEnum.ACCESS_DENIED,
            PlatformErrorCodeEnum.NOT_FOUND, PlatformErrorCodeEnum.POLICY_DENIED, PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED,
            PlatformErrorCodeEnum.SPACE_READ_ONLY, PlatformErrorCodeEnum.UNAUTHENTICATED);

    public static boolean isItemDenial(PlatformException failure) {
        return ITEM_DENIALS.contains(failure.getCode());
    }
    private final ArticleOrganizationStore organization;
    private final ArticleSharingStore store;
    private final ArticleJdbcStore articles;
    private final AuthorizationService authorization;
    private final ContainerGrantService grants;
    private final IdentityProvider identities;
    private final ArticleOrganizationCommands commands;
    private final JdbcTransactionRunner transactions;

    public ArticleSharingService(ArticleOrganizationStore organization, ArticleSharingStore store, ArticleJdbcStore articles,
                                 AuthorizationService authorization, ContainerGrantService grants,
                                 IdentityProvider identities, ArticleOrganizationCommands commands, JdbcTransactionRunner transactions) {
        this.organization = organization;
        this.store = store;
        this.articles = articles;
        this.authorization = authorization;
        this.grants = grants;
        this.identities = identities;
        this.commands = commands;
        this.transactions = transactions;
    }

    /**
     * 分享规则或预览所选的文章与接收范围。
     *
     * @param articleId      文章标识
     * @param generation     当前处理或使用的代次
     * @param articleVersion 文章资源版本
     * @param aclVersion     访问控制版本
     */
    public record Selection(String articleId, long generation, long articleVersion, long aclVersion) {
        public Selection {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(generation);
            ArticleContracts.version(articleVersion);
            ArticleContracts.version(aclVersion);
        }
    }

    /**
     * 共享规则当前的处理状态。
     *
     * @param rule     当前处理的共享或交付规则
     * @param attempts 后台任务已尝试次数
     */
    public record RuleStatus(ShareRule rule, List<ShareJobStatus> attempts) {
    }

    /**
     * 自动共享任务的进度和重试状态。
     *
     * @param articleId 文章标识
     * @param state 当前处理状态
     * @param reason 保存、状态变更或未处理的原因
     * @param acceptedAt 操作受理时间
     */
    public record ShareJobStatus(String articleId, String state, String reason, Instant acceptedAt) {
    }

    /**
     * 文章加入共享容器前的受众变化预览。
     *
     * @param recipients 本次共享选择的接收范围
     * @param confirmation 用户确认的预览或受众凭据
     */
    public record JoinPreview(List<Recipient> recipients, String confirmation) {
    }

    public JoinPreview joinPreview(TrustedActor actor, Container container) {
        return transactions.readOnly(() -> {
            Action edit = container.resource().type().equals(ARTICLE_FOLDER) ? ARTICLE_FOLDER_EDIT : COLLECTION_EDIT;
            if (!commands.allows(actor, container.scope(), container.resource(), edit)) {
                throw new ArticleFailure(NOT_FOUND);
            }
            return joinPreview(actor, container, false);
        });
    }

    void verifyJoin(TrustedActor actor, Scope scope, ResourceType type, String id, String confirmation) {
        JoinPreview preview = joinPreview(actor, new Container(scope, new ResourceRef(scope.tenantId(), type, id)), true);
        if (!preview.recipients().isEmpty()) {
            expect(preview.confirmation().equals(confirmation));
        }
    }

    private JoinPreview joinPreview(TrustedActor actor, Container container, boolean current) {
        Scope scope = container.scope();
        List<String> fields = new ArrayList<>(List.of(actor.principal().subjectId(), scope.tenantId(), scope.workspaceId(),
                container.resource().type().value(), container.resource().resourceId()));
        List<Recipient> recipients = new ArrayList<>();
        for (String id : store.rules(container, true)) {
            ShareRule rule = find(scope, id, current);
            if (!expired(rule)) {
                fields.add(rule.id());
                fields.add(Long.toString(rule.version()));
                recipients.add(rule.recipient());
            }
        }
        return new JoinPreview(recipients.stream().distinct().toList(), DefaultCommandExecutor.digest(fields));
    }

    public SharePreview preview(TrustedActor actor, Container container, long page) {
        if (page < 1 || page > 100) {
            throw new IllegalArgumentException("invalid preview page");
        }
        return transactions.readOnly(() -> {
            requireContainer(actor, container);
            long start = (page - 1) * 100;
            List<ShareItem> visible = new ArrayList<>();
            long count = 0;
            for (Relation relation : allRelations(container)) {
                ResourceRef ref = article(container.scope(), relation.articleId());
                AccessDecision read = authorization.check(actor, request(container.scope(), ref, ARTICLE_READ));
                if (!read.allowed() || count++ < start) {
                    continue;
                }
                boolean permitted = commands.allows(actor, container.scope(), ref, ARTICLE_SHARE)
                        || commands.allows(actor, container.scope(), ref, RESOURCE_ACCESS_MANAGE);
                String title = articles.head(container.scope().tenantId(), relation.articleId(), false)
                        .map(row -> row.view().title()).orElse("");
                visible.add(new ShareItem(relation.articleId(), relation.generation(), read.versions().resourceVersion(),
                        read.versions().aclVersion(), permitted, permitted ? null : "NO_SHARE_PERMISSION", title, null));
                if (visible.size() == 100) {
                    break;
                }
            }
            return new SharePreview(containerVersion(container, false), visible);
        });
    }

    public SharePreview preview(TrustedActor actor, Container container, long page, Recipient recipient, Instant expiresAt) {
        SharePreview preview = preview(actor, container, page);
        if (recipient == null) {
            return preview;
        }
        Scope scope = container.scope();
        GrantRecipient target = recipient.grantRecipient(scope);
        return transactions.required(() -> {
            grants.prepareSubjects(actor, subjectRecipients(recipient));
            commands.requireCurrent(actor, scope, container.resource(), shareAction(container));
            grants.validateRecipient(actor, scope, container.resource(), target, expiresAt);
            expect(containerVersion(container, true) == preview.containerVersion());
            List<ShareItem> result = new ArrayList<>();
            for (ShareItem item : preview.items()) {
                validateSelection(actor, container, new Selection(item.articleId(), item.generation(), item.articleVersion(), item.aclVersion()));
                String reason = item.reason();
                Boolean alreadyReadable = null;
                if (item.shareable()) {
                    try {
                        alreadyReadable = grants.previewRead(actor, scope, article(scope, item.articleId()), target, expiresAt);
                        if (restrictionBlocks(new Target(scope, item.articleId()), recipient)) {
                            reason = "ARTICLE_RESTRICTED";
                        }
                    } catch (PlatformException failure) {
                        if (!ITEM_DENIALS.contains(failure.getCode())) {
                            throw failure;
                        }
                        reason = failure.getCode().name();
                    }
                }
                result.add(new ShareItem(item.articleId(), item.generation(), item.articleVersion(), item.aclVersion(),
                        reason == null, reason, item.title(), alreadyReadable));
            }
            return new SharePreview(preview.containerVersion(), result);
        });
    }

    public List<ShareRule> rules(TrustedActor actor, Container container) {
        return transactions.required(() -> {
            grants.requireShareReduction(actor, container.scope(), container.resource());
            return store.rules(container, false).stream().map(id -> publicRule(actor, find(container.scope(), id, true), true)).toList();
        });
    }

    public RuleStatus status(TrustedActor actor, Scope scope, String id) {
        return transactions.required(() -> {
            ShareRule snapshot = find(scope, id, false);
            grants.requireShareReduction(actor, scope, snapshot.container().resource());
            ShareRule rule = find(scope, id, true);
            List<ShareJobStatus> attempts = store.jobs(scope, id).stream()
                    .filter(job -> readableCurrent(actor, scope, job.articleId()))
                    .map(job -> new ShareJobStatus(job.articleId(), job.state(), job.reason(), job.acceptedAt())).toList();
            return new RuleStatus(publicRule(actor, rule, true), attempts);
        });
    }

    public CommandReceipt<RuleResult> create(TrustedActor actor, CommandMeta meta, Container container, Recipient recipient,
                                             ShareMode mode, Instant expires, long expectedContainer,
                                             List<Selection> selected, List<Exclusion> exclusions) {
        List<Exclusion> omitted = normalizeExclusions(exclusions, 100);
        List<Selection> selection = List.copyOf(selected);
        List<String> fields = createFields(container, recipient, mode, expires, expectedContainer, selection, omitted);
        Set<String> chosen = selection.stream().map(Selection::articleId).collect(java.util.stream.Collectors.toSet());
        Scope scope = container.scope();
        GrantRecipient resolved = recipient.grantRecipient(scope);
        return transactions.required(() -> {
            grants.prepareSubjects(actor, subjectRecipients(recipient));
            return commands.execute(actor, scope, meta, "article:sharing:create", ArticleOrganization.RULE_RESULT, RuleResult.class, fields,
                    List.of(request(scope, container.resource(), shareAction(container))), result -> verifyReceipt(actor, result), operation -> {
                        expect(containerVersion(container, true) == expectedContainer);
                        grants.validateRecipient(actor, scope, container.resource(), resolved, expires);
                        validateVisibleExclusions(actor, scope, omitted);
                        if (store.rules(container, false).size() >= 100) {
                            throw new ArticleFailure(LIMIT_EXCEEDED);
                        }
                        for (Selection item : selection) {
                            validateSelection(actor, container, item);
                        }
                        List<Exclusion> excluded = new ArrayList<>(omitted);
                        if (mode == ShareMode.AUTOMATIC) {
                            for (Relation relation : allRelations(container)) {
                                if (!chosen.contains(relation.articleId())) {
                                    excluded.add(new Exclusion(relation.articleId(), null));
                                }
                            }
                        }
                        ShareRule rule = new ShareRule(commands.id(), container, recipient, mode, expires, 0,
                                excluded.stream().distinct().toList());
                        store.insert(rule, actor.principal().subjectId());
                        List<ShareItem> results = new ArrayList<>();
                        for (Selection item : selection) {
                            results.add(deliver(actor, rule, resolved, item));
                        }
                        commands.changed(actor, scope, "article:sharing:created", operation, rule.id(), 0);
                        return new Result<>(new RuleResult(publicRule(actor, rule, true), results), 0);
                    });
        });
    }

    public static List<String> createFields(Container container, Recipient recipient, ShareMode mode, Instant expires,
                                             long expectedContainer, List<Selection> selected, List<Exclusion> omitted) {
        if (mode == null || mode == ShareMode.REVOKED || selected.size() > 100 || mode == ShareMode.FIXED && selected.isEmpty()) {
            throw new IllegalArgumentException("invalid share selection");
        }
        ArticleContracts.version(expectedContainer);
        Set<String> chosen = new LinkedHashSet<>();
        for (Selection item : selected) {
            if (!chosen.add(item.articleId())) {
                throw new IllegalArgumentException("duplicate share selection");
            }
        }
        List<String> fields = new ArrayList<>(List.of(container.resource().type().value(), container.resource().resourceId(),
                mode.name(), recipient.kind().name(), recipient.value(), Objects.toString(expires, ""), Long.toString(expectedContainer)));
        for (Selection item : selected) {
            fields.addAll(List.of(item.articleId(), Long.toString(item.generation()), Long.toString(item.articleVersion()),
                    Long.toString(item.aclVersion())));
        }
        appendExclusions(fields, omitted);
        return fields;
    }

    public CommandReceipt<RuleResult> update(TrustedActor actor, CommandMeta meta, Container container,
                                             String id, long expected, ShareMode nextMode, List<Exclusion> requested) {
        ArticleContracts.resourceId(id);
        ArticleContracts.version(expected);
        List<Exclusion> exclusions = requested == null ? null : normalizeExclusions(requested, 10000);
        Scope scope = container.scope();
        List<String> fields = updateFields(container, id, expected, nextMode, exclusions);
        boolean revoke = nextMode == ShareMode.REVOKED;
        ResourceRef workspace = new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
        AccessRequest gate = revoke ? request(scope, workspace, WORKSPACE_READ)
                : request(scope, container.resource(), shareAction(container));
        return commands.execute(actor, scope, meta, "article:sharing:update", ArticleOrganization.RULE_RESULT, RuleResult.class, fields,
                List.of(gate), result -> {
                    if (revoke) {
                        grants.requireShareReduction(actor, scope, container.resource());
                    }
                    verifyReceipt(actor, result);
                }, operation -> {
                    if (revoke) {
                        grants.requireShareReduction(actor, scope, container.resource());
                    }
                    ShareRule old = find(scope, id, true);
                    if (!old.container().equals(container)) {
                        throw new ArticleFailure(NOT_FOUND);
                    }
                    expect(old.version() == expected);
                    if (old.mode() == ShareMode.REVOKED || nextMode == ShareMode.AUTOMATIC && old.mode() != ShareMode.AUTOMATIC) {
                        throw new IllegalArgumentException("invalid share mode transition");
                    }
                    List<Exclusion> nextExclusions = old.exclusions();
                    if (exclusions != null && !revoke) {
                        validateVisibleExclusions(actor, scope, exclusions);
                        Set<Exclusion> merged = new LinkedHashSet<>(exclusions);
                        for (Exclusion exclusion : old.exclusions()) {
                            if (exclusion.articleId() != null && !readableCurrent(actor, scope, exclusion.articleId())) {
                                merged.add(exclusion);
                            }
                        }
                        nextExclusions = List.copyOf(merged);
                    }
                    if (nextMode == old.mode() && Set.copyOf(nextExclusions).equals(Set.copyOf(old.exclusions()))) {
                        return new Result<>(new RuleResult(publicRule(actor, old, true), List.of()), expected);
                    }
                    if (old.mode() == ShareMode.AUTOMATIC && nextMode == ShareMode.FIXED) {
                        for (Source source : store.sources(id, true)) {
                            if (ArticleSharingStore.relation(organization, container, source.articleId(), true)
                                    .filter(generation -> generation == source.generation()).isEmpty()) {
                                store.disableSource(source.grantId());
                            }
                        }
                    }
                    ArticleContracts.version(expected + 1);
                    ShareRule next = new ShareRule(id, container, old.recipient(), nextMode, old.expiresAt(), expected + 1, nextExclusions);
                    expect(store.update(next, expected));
                    grants.sourceChanged(actor, scope, container.resource(), operation);
                    return new Result<>(new RuleResult(publicRule(actor, next, true), List.of()), next.version());
                });
    }

    public static List<String> updateFields(Container container, String id, long expected, ShareMode nextMode, List<Exclusion> exclusions) {
        List<String> fields = new ArrayList<>(List.of(container.resource().type().value(), container.resource().resourceId(), id,
                Long.toString(expected), nextMode.name(), exclusions == null ? "KEEP" : "REPLACE"));
        if (exclusions != null) {
            appendExclusions(fields, exclusions);
        }
        return fields;
    }

    public CommandReceipt<RuleResult> retry(TrustedActor actor, CommandMeta meta, Container container,
                                            String id, long expected, String articleId) {
        ArticleContracts.resourceId(id);
        ArticleContracts.resourceId(articleId);
        ArticleContracts.version(expected);
        Scope scope = container.scope();
        return commands.execute(actor, scope, meta, "article:sharing:retry", ArticleOrganization.RULE_RESULT, RuleResult.class,
                List.of(id, articleId, Long.toString(expected)),
                List.of(request(scope, container.resource(), shareAction(container)), request(scope, article(scope, articleId), ARTICLE_READ)),
                result -> verifyReceipt(actor, result), operation -> {
                    ShareRule rule = find(scope, id, true);
                    if (!rule.container().equals(container)) {
                        throw new ArticleFailure(NOT_FOUND);
                    }
                    expect(rule.version() == expected);
                    if (rule.mode() != ShareMode.AUTOMATIC) {
                        throw new IllegalArgumentException("automatic sharing is not active");
                    }
                    long generation = ArticleSharingStore.relation(organization, container, articleId, true)
                            .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    enqueue(actor, rule, articleId, generation);
                    commands.changed(actor, scope, "article:sharing:retry", operation, id, expected);
                    return new Result<>(new RuleResult(publicRule(actor, rule, true), List.of()), expected);
                });
    }

    void onJoin(TrustedActor actor, Container container, Relation relation) {
        for (String id : store.rules(container, true)) {
            ShareRule rule = find(container.scope(), id, true);
            if (!expired(rule) && !globallyExcluded(rule, relation.articleId())) {
                enqueue(actor, rule, relation.articleId(), relation.generation());
            }
        }
    }

    void articleCreated(TrustedActor actor, Target target, String folderId) {
        if (folderId != null) {
            organization.advanceFolder(target.scope(), folderId);
            onJoin(actor, new Container(target.scope(), new ResourceRef(target.scope().tenantId(), ARTICLE_FOLDER, folderId)),
                    new Relation(target.articleId(), organization.folderGeneration(target, true), 0));
        }
    }

    void relationRemoved(TrustedActor actor, Container container, String operation) {
        if (!store.rules(container, true).isEmpty()) {
            grants.sourceChanged(actor, container.scope(), container.resource(), operation);
        }
    }

    void retireAutomaticRules(TrustedActor actor, Container container, String operation) {
        List<String> rules = store.rules(container, true);
        for (String id : rules) {
            ShareRule old = find(container.scope(), id, true);
            ArticleContracts.version(old.version() + 1);
            expect(store.update(new ShareRule(old.id(), old.container(), old.recipient(), ShareMode.REVOKED,
                    old.expiresAt(), old.version() + 1, old.exclusions()), old.version()));
        }
        if (!rules.isEmpty()) {
            grants.sourceChanged(actor, container.scope(), container.resource(), operation);
        }
    }

    private void enqueue(TrustedActor actor, ShareRule rule, String articleId, long generation) {
        if (!store.hasSource(rule, articleId, generation)) {
            store.enqueue(new Job(commands.id(), rule.container().scope(), rule.id(), articleId, generation, rule.version(),
                    actor.principal().subjectId(), commands.now(), 0, "PENDING", null));
        }
    }

    @Scheduled(fixedDelay = 2500)
    public void processPending() {
        for (Job job : transactions.readOnly(() -> store.ready(commands.now()))) {
            try {
                process(job);
            } catch (PlatformException failure) {
                finishFailure(job, ITEM_DENIALS.contains(failure.getCode()) ? failure.getCode().name() : "AUTHORITY_UNAVAILABLE",
                        !ITEM_DENIALS.contains(failure.getCode()));
            } catch (RuntimeException failure) {
                LOG.warn("Article share job {} failed", job.id(), failure);
                finishFailure(job, "AUTHORITY_UNAVAILABLE", true);
            }
        }
    }

    private void process(Job candidate) {
        Optional<Principal> principal = identities.findBySubjectId(candidate.actor());
        if (principal.isEmpty() || principal.get().status() != PrincipalStatusEnum.ACTIVE) {
            finishFailure(candidate, "ACTOR_UNAVAILABLE", false);
            return;
        }
        TrustedActor actor = new TrustedActor(principal.get(), candidate.acceptedAt());
        transactions.required(() -> {
            ShareRule snapshot = store.rule(candidate.scope(), candidate.ruleId(), false).orElse(null);
            if (snapshot == null) {
                store.finish(candidate, "SKIPPED", "SOURCE_CHANGED", commands.now());
                return null;
            }
            grants.prepareSubjects(actor, subjectRecipients(snapshot.recipient()));
            ResourceRef ref = article(candidate.scope(), candidate.articleId());
            VerifiedAccess read = authorization.requireInCurrentTransaction(actor, request(candidate.scope(), ref, ARTICLE_READ));
            Job job = store.currentJob(candidate.id()).orElseThrow();
            if (!job.state().equals("PENDING") || job.attempts() != candidate.attempts()) {
                return null;
            }
            ShareRule rule = find(job.scope(), job.ruleId(), true);
            if (rule.mode() != ShareMode.AUTOMATIC || rule.version() != job.ruleVersion() || expired(rule)
                    || ArticleSharingStore.relation(organization, rule.container(), job.articleId(), true)
                    .filter(generation -> generation == job.generation()).isEmpty()) {
                store.finish(job, "SKIPPED", "SOURCE_CHANGED", commands.now());
                return null;
            }
            if (store.hasSource(rule, job.articleId(), job.generation())) {
                store.finish(job, "SHARED", null, commands.now());
                return null;
            }
            ShareItem result = deliver(actor, rule, rule.recipient().grantRecipient(job.scope()),
                    new Selection(job.articleId(), job.generation(), read.versions().resourceVersion(), read.versions().aclVersion()));
            store.finish(job, result.shareable() ? "SHARED" : "SKIPPED", result.reason(), commands.now());
            return null;
        });
    }

    private void finishFailure(Job job, String reason, boolean retryable) {
        transactions.required(() -> {
            boolean retry = retryable && job.attempts() < 4;
            store.finish(job, retry ? "PENDING" : "FAILED", reason,
                    commands.now().plusSeconds(retry ? 1L << (job.attempts() + 1) : 0L));
            return null;
        });
    }

    private ShareItem deliver(TrustedActor actor, ShareRule rule, GrantRecipient recipient, Selection item) {
        Scope scope = rule.container().scope();
        Target target = new Target(scope, item.articleId());
        if (globallyExcluded(rule, item.articleId())
                || rule.recipient().kind() == RecipientKind.SUBJECT
                && ArticleSharingStore.excluded(rule, item.articleId(), rule.recipient().value())) {
            return outcome(item, "EXCLUDED");
        }
        if (restrictionBlocks(target, rule.recipient())) {
            return outcome(item, "ARTICLE_RESTRICTED");
        }
        try {
            ResourceAccessViews.GrantView grant = grants.grantRead(actor, scope, article(scope, item.articleId()), recipient,
                    rule.expiresAt(), rule.id(), item.aclVersion());
            store.insertSource(rule, grant.id(), item.articleId(), item.generation());
            return outcome(item, null);
        } catch (PlatformException failure) {
            if (!ITEM_DENIALS.contains(failure.getCode())) {
                throw failure;
            }
            return outcome(item, failure.getCode().name());
        }
    }

    private boolean restrictionBlocks(Target target, Recipient recipient) {
        ArticleJdbcStore.Head head = articles.head(target.scope().tenantId(), target.articleId(), true)
                .filter(row -> row.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (head.restriction().equals("UNRESTRICTED")) {
            return false;
        }
        if (recipient.kind() != RecipientKind.SUBJECT) {
            return true;
        }
        boolean listed = organization.restrictedSubject(target, recipient.value(), true);
        return head.restriction().equals("ALLOW_LIST") ? !listed : listed;
    }

    private void validateSelection(TrustedActor actor, Container container, Selection item) {
        Scope scope = container.scope();
        VerifiedAccess read = authorization.requireInCurrentTransaction(actor, request(scope, article(scope, item.articleId()), ARTICLE_READ));
        expect(read.versions().resourceVersion() == item.articleVersion() && read.versions().aclVersion() == item.aclVersion()
                && ArticleSharingStore.relation(organization, container, item.articleId(), true)
                .filter(generation -> generation == item.generation()).isPresent());
    }

    private ShareRule find(Scope scope, String id, boolean current) {
        return store.rule(scope, id, current).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private long containerVersion(Container container, boolean current) {
        Scope scope = container.scope();
        String id = container.resource().resourceId();
        if (container.resource().type().equals(ARTICLE_FOLDER)) {
            return organization.folder(scope, id, current).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().version();
        }
        return organization.collection(scope.tenantId(), id, current)
                .filter(row -> row.view().scope().equals(scope)).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().membershipVersion();
    }

    private List<Relation> allRelations(Container container) {
        List<Relation> result = new ArrayList<>();
        Scope scope = container.scope();
        String id = container.resource().resourceId();
        for (long offset = 0; offset <= 10000; offset += 100) {
            List<Relation> batch = container.resource().type().equals(ARTICLE_FOLDER)
                    ? organization.folderArticles(scope, id, 100, offset)
                    : organization.members(scope, id, null, false, 100, offset);
            result.addAll(batch);
            if (batch.size() < 100 && result.size() <= 10000) {
                return result;
            }
        }
        throw new ArticleFailure(LIMIT_EXCEEDED);
    }

    private void requireContainer(TrustedActor actor, Container container) {
        if (!commands.allows(actor, container.scope(), container.resource(), shareAction(container))) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    public static Action shareAction(Container container) {
        if (container.resource().type().equals(ARTICLE_FOLDER)) {
            return ARTICLE_FOLDER_SHARE;
        }
        if (container.resource().type().equals(COLLECTION)) {
            return COLLECTION_SHARE;
        }
        throw new IllegalArgumentException("sharing container must be a folder or collection");
    }

    private static ShareItem outcome(Selection item, String reason) {
        return new ShareItem(item.articleId(), item.generation(), item.articleVersion(), item.aclVersion(), reason == null, reason, null, null);
    }

    private boolean expired(ShareRule rule) {
        return rule.expiresAt() != null && !rule.expiresAt().isAfter(commands.now());
    }

    private static boolean globallyExcluded(ShareRule rule, String articleId) {
        return ArticleSharingStore.excluded(rule, articleId, null);
    }

    private static List<String> subjectRecipients(Recipient recipient) {
        return recipient.kind() == RecipientKind.SUBJECT ? List.of(recipient.value()) : List.of();
    }

    public static List<Exclusion> normalizeExclusions(List<Exclusion> entries, int maximum) {
        if (entries.size() > maximum) {
            throw new IllegalArgumentException("too many share exclusions");
        }
        return entries.stream().distinct().sorted(Comparator.comparing((Exclusion item) -> Objects.toString(item.articleId(), ""))
                .thenComparing(item -> Objects.toString(item.subjectId(), ""))).toList();
    }

    private static void appendExclusions(List<String> fields, List<Exclusion> exclusions) {
        for (Exclusion item : exclusions) {
            fields.addAll(List.of(Objects.toString(item.articleId(), ""), Objects.toString(item.subjectId(), "")));
        }
    }

    private void validateVisibleExclusions(TrustedActor actor, Scope scope, List<Exclusion> exclusions) {
        for (Exclusion exclusion : exclusions) {
            if (exclusion.articleId() != null && !readableCurrent(actor, scope, exclusion.articleId())) {
                throw new ArticleFailure(NOT_FOUND);
            }
        }
    }

    private boolean readableCurrent(TrustedActor actor, Scope scope, String id) {
        try {
            authorization.requireInCurrentTransaction(actor, request(scope, article(scope, id), ARTICLE_READ));
            return true;
        } catch (PlatformException failure) {
            if (ITEM_DENIALS.contains(failure.getCode())) {
                return false;
            }
            throw failure;
        }
    }

    private ShareRule publicRule(TrustedActor actor, ShareRule rule, boolean current) {
        Scope scope = rule.container().scope();
        List<Exclusion> visible = rule.exclusions().stream().filter(exclusion -> exclusion.articleId() == null
                || (current ? readableCurrent(actor, scope, exclusion.articleId())
                : commands.allows(actor, scope, article(scope, exclusion.articleId()), ARTICLE_READ))).toList();
        return new ShareRule(rule.id(), rule.container(), rule.recipient(), rule.mode(), rule.expiresAt(), rule.version(), visible);
    }

    private static ResourceRef article(Scope scope, String id) {
        return new ResourceRef(scope.tenantId(), ARTICLE, id);
    }

    private void verifyReceipt(TrustedActor actor, RuleResult result) {
        Scope scope = result.rule().container().scope();
        validateVisibleExclusions(actor, scope, result.rule().exclusions());
        for (ShareItem item : result.results()) {
            commands.requireCurrent(actor, scope, article(scope, item.articleId()), ARTICLE_READ);
        }
    }
}
