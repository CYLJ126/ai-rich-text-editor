package com.arte.article.application;

import com.arte.ai.serialization.CanonicalJson;
import com.arte.article.application.ArticleReadData.RevisionData;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.Create;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleGovernance;
import com.arte.article.contract.ArticleGovernance.*;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleGovernanceStore.Versioned;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleDocumentStore.Head;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceMembershipStore;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.platform.PlatformChecks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 管理写作模板、文章引用、审阅、维护和通知。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
public final class ArticleGovernanceService {

    private static final Logger LOG = LoggerFactory.getLogger(ArticleGovernanceService.class);
    public static final Profile EMPTY_PROFILE = new Profile(false, "", "", "", "", "", false);
    public static final WorkspaceTerms EMPTY_TERMS = new WorkspaceTerms(false, "", "", "", false);
    private static final Pattern MENTION = Pattern.compile("@\\{([A-Za-z0-9_-]{1,128})}");

    private final ArticleGovernanceStore store;
    private final ArticleDocumentStore articles;
    private final ArticleWritingService writing;
    private final ArticleDocumentCodec codec;
    private final ArticleOrganizationCommands commands;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final SynchronousTransactionRunner tx;
    private final IdentityProvider identities;
    private final WorkspaceMembershipStore members;
    private final ContainerGrantService grants;
    private String reminderCursor = "";

    public ArticleGovernanceService(ArticleGovernanceStore store, ArticleDocumentStore articles, ArticleWritingService writing,
                                    ArticleDocumentCodec codec, ArticleOrganizationCommands commands, AuthorizationService authorization,
                                    WorkspaceWriteGuard guard, SynchronousTransactionRunner tx, IdentityProvider identities,
                                    WorkspaceMembershipStore members, ContainerGrantService grants) {
        this.store = store;
        this.articles = articles;
        this.writing = writing;
        this.codec = codec;
        this.commands = commands;
        this.authorization = authorization;
        this.guard = guard;
        this.tx = tx;
        this.identities = identities;
        this.members = members;
        this.grants = grants;
    }

    public List<Template> templates(TrustedActor actor, Scope scope) {
        return tx.readOnly(() -> {
            authorization.require(actor, workspace(scope, WORKSPACE_READ));
            List<Template> visible = new ArrayList<>();
            String after = "";
            for (int page = 0; page < 10 && visible.size() < 50; page++) {
                List<Template> candidates = store.templates(scope, after);
                if (candidates.isEmpty()) {
                    break;
                }
                for (Template template : candidates) {
                    Target target = template.source().target();
                    if (visible.size() < 50 && allowed(actor, target, ARTICLE_READ)) {
                        visible.add(template);
                    }
                }
                after = candidates.getLast().id();
            }
            return List.copyOf(visible);
        });
    }

    public CommandReceipt<Changed> registerTemplate(TrustedActor actor, CreateTemplate input, CommandMeta meta) {
        Target source = input.source().target();
        String name = normalizeTemplateName(input.name());
        if (input.source().nodeId() != null) {
            throw new IllegalArgumentException("Template requires a full revision");
        }
        return change(actor, source.scope(), meta, "article:template:create", input,
                List.of(article(source, ARTICLE_READ), article(source, ARTICLE_EDIT), article(source, ARTICLE_EXPORT)), operation -> {
                    requireReusable(input.source());
                    Template template = new Template(commands.id(), input.source(), name, true, 1);
                    store.insertTemplate(template, commands.now());
                    commands.changed(actor, source.scope(), "article:template:created", operation, source.articleId(), 1);
                    return new Changed(template.id(), 1);
                });
    }

    public static String normalizeTemplateName(String input) {
        return text(input, 120, true);
    }

    public CommandReceipt<Changed> disableTemplate(TrustedActor actor, DisableTemplate input, CommandMeta meta) {
        Template observed = template(actor, input.scope(), input.id());
        Target source = observed.source().target();
        return change(actor, input.scope(), meta, "article:template:disable", input,
                List.of(article(source, ARTICLE_READ), article(source, ARTICLE_EDIT)), operation -> {
                    expect(store.disableTemplate(input.scope(), input.id(), input.version()));
                    commands.changed(actor, source.scope(), "article:template:disabled", operation, source.articleId(), input.version() + 1);
                    return new Changed(input.id(), input.version() + 1);
                });
    }

    public CommandReceipt<SaveReceipt> useTemplate(TrustedActor actor, UseTemplate input, CommandMeta meta) {
        Template observed = template(actor, input.scope(), input.id());
        Target source = observed.source().target();
        List<AccessRequest> checks = List.of(article(source, ARTICLE_READ), article(source, ARTICLE_EXPORT), workspace(input.scope(), ARTICLE_CREATE));
        return commands.execute(actor, input.scope(), meta, "article:template:use", ArticleWriting.SAVE_RESULT_SCHEMA, SaveReceipt.class,
                List.of(CanonicalJson.digest(input)), checks,
                previous -> authorization.requireInCurrentTransaction(actor, article(new Target(input.scope(), previous.articleId()), ARTICLE_READ)),
                operation -> {
                    Template template = store.template(input.scope(), input.id(), true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    expect(template.active() && template.version() == input.version());
                    RevisionData original = requireReusable(template.source());
                    String title = templateCopyTitle(input.title(), template.name());
                    ArticleDocumentCodec.Document copy = codec.copy(original.view().document());
                    SaveReceipt receipt = writing.create(actor, new Create(new CommandMeta(ContentDigests.key("template-create", operation), meta.traceId()),
                            input.scope(), null, title, new DocumentInput(original.view().document().schemaVersion(), copy.json()))).value();
                    store.copyDecision(receipt.articleId(), template, original.digest(), subject(actor), commands.now());
                    commands.changed(actor, input.scope(), "article:template:copied", operation, receipt.articleId(), receipt.articleVersion());
                    return new Result<>(receipt, receipt.articleVersion());
                });
    }

    public static String templateCopyTitle(String requested, String templateName) {
        return requested == null || requested.isBlank() ? templateName : text(requested, 500, true);
    }

    private RevisionData requireReusable(Fixed source) {
        Head head = head(source.target(), true);
        RevisionData original = fixed(source);
        if (!"UNRESTRICTED".equals(head.restriction()) || !ArticleAttachmentService.references(original.view().document().canonicalJson()).isEmpty()) {
            throw new ArticleFailure(PROPAGATION_DENIED);
        }
        return original;
    }

    private Template template(TrustedActor actor, Scope scope, String id) {
        ArticleContracts.resourceId(id);
        Template value = store.template(scope, id, false).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        requireRead(actor, value.source().target());
        return value;
    }

    public CommandReceipt<Changed> link(TrustedActor actor, CreateLink input, CommandMeta meta) {
        Target target = input.article().target();
        Target source = input.source().target();
        if (!target.scope().equals(source.scope()) || target.equals(source)) {
            throw new IllegalArgumentException("Invalid link scope");
        }
        return change(actor, target.scope(), meta, "article:reference:create", input,
                List.of(article(target, ARTICLE_READ), article(target, ARTICLE_EDIT), article(source, ARTICLE_READ)), operation -> {
                    expect(head(target, true).view().revisionNo() == input.article().revisionNo());
                    fixed(input.article());
                    fixed(input.source());
                    Link link = new Link(commands.id(), input.article(), input.source(), commands.now());
                    store.insertLink(link);
                    commands.changed(actor, target.scope(), "article:reference:created", operation, target.articleId(), 1);
                    return new Changed(link.id(), 1);
                });
    }

    public CommandReceipt<Changed> unlink(TrustedActor actor, Target target, String id, CommandMeta meta) {
        ArticleContracts.resourceId(id);
        return change(actor, target.scope(), meta, "article:reference:delete", List.of(target, id),
                List.of(article(target, ARTICLE_READ), article(target, ARTICLE_EDIT)), operation -> {
                    if (!store.deleteLink(target, id)) {
                        throw new ArticleFailure(NOT_FOUND);
                    }
                    commands.changed(actor, target.scope(), "article:reference:removed", operation, target.articleId(), 2);
                    return new Changed(id, 2);
                });
    }

    public Links links(TrustedActor actor, Target target) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            return new Links(linkViews(actor, target, false), linkViews(actor, target, true));
        });
    }

    private List<LinkView> linkViews(TrustedActor actor, Target target, boolean incoming) {
        List<LinkView> visible = new ArrayList<>();
        String after = "";
        for (int page = 0; page < 10 && visible.size() < 50; page++) {
            List<Link> candidates = store.links(target, incoming, after);
            if (candidates.isEmpty()) {
                break;
            }
            for (Link link : candidates) {
                if (visible.size() == 50) {
                    break;
                }
                Fixed other = incoming ? link.article() : link.source();
                if (allowed(actor, other.target(), ARTICLE_READ)) {
                    Head head = head(other.target(), false);
                    LinkState state = !hasNode(other, head.view().revisionNo()) ? LinkState.ANCHOR_UNAVAILABLE
                            : head.view().revisionNo() != other.revisionNo() ? LinkState.SOURCE_UPDATED : LinkState.CURRENT;
                    visible.add(new LinkView(link.id(), link.article(), link.source(), fixed(other).view().summary().title(), state));
                } else if (!incoming) {
                    visible.add(new LinkView(link.id(), link.article(), null, null, LinkState.UNAVAILABLE));
                }
            }
            after = candidates.getLast().id();
        }
        return List.copyOf(visible);
    }

    public List<String> reviewers(TrustedActor actor, Target target, long page) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            return members.list(target.scope(), new PageQuery(page, 50)).records().stream()
                    .map(member -> member.subjectId()).filter(subject -> eligible(subject, target, ARTICLE_COMMENT, false)).toList();
        });
    }

    public List<ReviewView> reviews(TrustedActor actor, Target target) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            long revision = head(target, false).view().revisionNo();
            boolean edit = allowed(actor, target, ARTICLE_EDIT);
            return store.reviews(target).stream()
                    .filter(review -> edit || participant(actor, review))
                    .map(review -> new ReviewView(review, review.fixed().revisionNo() == revision,
                            eligible(review.reviewer(), target, ARTICLE_COMMENT, false), store.notes(review.id()))).toList();
        });
    }

    public CommandReceipt<Changed> requestReview(TrustedActor actor, RequestReview input, CommandMeta meta) {
        Target target = input.fixed().target();
        String reviewer = input.reviewer();
        PlatformChecks.id(reviewer, "reviewer");
        String instruction = normalizeReviewInstruction(input.instruction());
        if (input.fixed().nodeId() != null || reviewer.equals(subject(actor))) {
            throw new IllegalArgumentException("Invalid review request");
        }
        return withRecipient(actor, reviewer, () -> change(actor, target.scope(), meta, "article:review:create", input,
                List.of(article(target, ARTICLE_READ), article(target, ARTICLE_EDIT)), operation -> {
                    fixed(input.fixed());
                    requireRecipient(reviewer, target, ARTICLE_COMMENT);
                    Review review = new Review(commands.id(), input.fixed(), subject(actor), reviewer, instruction, ReviewState.REQUESTED, 1, commands.now());
                    store.insertReview(review);
                    notice(reviewer, target, NoticeKind.REVIEW_REQUEST, review.id(), operation);
                    commands.changed(actor, target.scope(), "article:review:requested", operation, target.articleId(), 1);
                    return new Changed(review.id(), 1);
                }));
    }

    public static String normalizeReviewInstruction(String input) {
        return text(input, 1000, false);
    }

    public CommandReceipt<Changed> updateReview(TrustedActor actor, UpdateReview input, CommandMeta meta) {
        Target target = input.target();
        ArticleContracts.resourceId(input.id());
        Objects.requireNonNull(input.action());
        String note = normalizeReviewNote(input.note(), input.action());
        boolean managing = input.action() == ReviewAction.CANCEL || input.action() == ReviewAction.REASSIGN;
        String replacement = input.action() == ReviewAction.REASSIGN ? input.reviewer() : null;
        if (input.action() == ReviewAction.REASSIGN) {
            PlatformChecks.id(replacement, "reviewer");
        }
        return withRecipient(actor, replacement, () -> change(actor, target.scope(), meta, "article:review:update", input,
                List.of(article(target, ARTICLE_READ), article(target, managing ? ARTICLE_EDIT : ARTICLE_COMMENT)), operation -> {
                    Review old = store.review(target, input.id(), true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    if (!managing && (!participant(actor, old)
                            || input.action() != ReviewAction.COMMENT && !subject(actor).equals(old.reviewer()))) {
                        throw new ArticleFailure(ACCESS_DENIED);
                    }
                    expect(old.version() == input.version() && old.state() != ReviewState.CANCELLED);
                    if (input.action() != ReviewAction.COMMENT) {
                        expect(old.state() == ReviewState.REQUESTED || old.state() == ReviewState.CHANGES_REQUESTED);
                    }
                    String reviewer = old.reviewer();
                    if (input.action() == ReviewAction.REASSIGN) {
                        reviewer = replacement;
                        if (reviewer.equals(old.requester())) {
                            throw new IllegalArgumentException("Reviewer cannot be the requester");
                        }
                        requireRecipient(reviewer, target, ARTICLE_COMMENT);
                    }
                    ReviewState state = switch (input.action()) {
                        case APPROVE -> ReviewState.APPROVED;
                        case REQUEST_CHANGES -> ReviewState.CHANGES_REQUESTED;
                        case CANCEL -> ReviewState.CANCELLED;
                        case REASSIGN -> ReviewState.REQUESTED;
                        case COMMENT -> old.state();
                    };
                    Review next = new Review(old.id(), old.fixed(), old.requester(), reviewer, old.instruction(), state, old.version() + 1, commands.now());
                    expect(store.updateReview(next, old.version()));
                    if (!note.isEmpty()) {
                        store.note(next.id(), new ReviewNote(commands.id(), subject(actor), note, commands.now()));
                    }
                    if (input.action() == ReviewAction.REASSIGN) {
                        notice(next.reviewer(), target, NoticeKind.REVIEW_REASSIGNED, next.id(), operation);
                    } else {
                        String recipient = subject(actor).equals(old.reviewer()) ? old.requester() : old.reviewer();
                        notice(recipient, target, NoticeKind.REVIEW_UPDATE, next.id(), operation);
                    }
                    commands.changed(actor, target.scope(), "article:review:changed", operation, target.articleId(), next.version());
                    return new Changed(next.id(), next.version());
                }));
    }

    public static String normalizeReviewNote(String input, ReviewAction action) {
        return text(input, 2000, action == ReviewAction.COMMENT || action == ReviewAction.REQUEST_CHANGES);
    }

    public MaintenanceView maintenance(TrustedActor actor, Target target) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            return store.maintenance(target, false).map(plan -> maintenanceView(actor, plan, false)).orElse(null);
        });
    }

    public CommandReceipt<Changed> maintain(TrustedActor actor, ChangeMaintenance input, CommandMeta meta) {
        Target target = input.target();
        String owner = input.owner();
        PlatformChecks.id(owner, "owner");
        String applicability = normalizeMaintenanceApplicability(input.applicability());
        return withRecipient(actor, owner, () -> change(actor, target.scope(), meta, "article:maintenance:save", input,
                List.of(article(target, ARTICLE_READ), article(target, ARTICLE_EDIT)), operation -> {
                    requireRecipient(owner, target, ARTICLE_READ);
                    Maintenance previous = store.maintenance(target, true).orElse(null);
                    expect(input.version() == (previous == null ? 0 : previous.version()));
                    Long verified = previous == null ? null : previous.verifiedRevision();
                    Instant verifiedAt = previous == null ? null : previous.verifiedAt();
                    if (input.verifyRevision() != null) {
                        expect(head(target, true).view().revisionNo() == input.verifyRevision());
                        verified = input.verifyRevision();
                        verifiedAt = commands.now();
                    }
                    Maintenance next = new Maintenance(target, owner, applicability, verified, verifiedAt, input.dueAt(), input.version() + 1);
                    expect(store.saveMaintenance(next, input.version()));
                    commands.changed(actor, target.scope(), "article:maintenance:changed", operation, target.articleId(), next.version());
                    return new Changed(target.articleId(), next.version());
                }));
    }

    public static String normalizeMaintenanceApplicability(String input) {
        return text(input, 1000, false);
    }

    private MaintenanceView maintenanceView(TrustedActor actor, Maintenance plan, boolean current) {
        long head = head(plan.target(), current).view().revisionNo();
        boolean sourceChanged = plan.verifiedAt() != null && sourceChanged(actor, plan);
        MaintenanceState state = plan.dueAt() != null && !commands.now().isBefore(plan.dueAt()) ? MaintenanceState.EXPIRED
                : plan.verifiedRevision() == null ? MaintenanceState.UNVERIFIED
                : plan.verifiedRevision() != head || sourceChanged ? MaintenanceState.NEEDS_UPDATE : MaintenanceState.VERIFIED;
        return new MaintenanceView(plan, state, sourceChanged);
    }

    private boolean sourceChanged(TrustedActor actor, Maintenance plan) {
        String after = "";
        for (int page = 0; page < 10; page++) {
            List<Link> links = store.links(plan.target(), false, after);
            if (links.isEmpty()) {
                return false;
            }
            for (Link link : links) {
                Target source = link.source().target();
                if (!allowed(actor, source, ARTICLE_READ)) {
                    return true;
                }
                Head latest = head(source, false);
                if (latest.view().revisionNo() != link.source().revisionNo()
                        && latest.view().updatedAt().isAfter(plan.verifiedAt())) {
                    return true;
                }
            }
            after = links.getLast().id();
        }
        return false;
    }

    public List<NoticeView> inbox(TrustedActor actor, Scope scope) {
        return tx.required(() -> guard.inCurrentTransaction(actor, List.of(workspace(scope, WORKSPACE_READ)), () -> {
            if (personal(scope, subject(actor)).value().muted()) {
                return List.of();
            }
            refreshMaintenance(actor, scope);
            List<NoticeView> result = new ArrayList<>();
            for (Notice value : store.inbox(scope, subject(actor))) {
                Target target = new Target(scope, value.articleId());
                if (allowed(actor, target, ARTICLE_READ) && canSeeNotice(actor, target, value)) {
                    result.add(new NoticeView(value.id(), target, head(target, false).view().title(), value.kind(),
                            value.referenceId(), value.createdAt(), value.readAt()));
                }
            }
            return List.copyOf(result);
        }));
    }

    private boolean canSeeNotice(TrustedActor actor, Target target, Notice value) {
        return switch (value.kind()) {
            case REVIEW_REQUEST, REVIEW_UPDATE, REVIEW_REASSIGNED -> store.review(target, value.referenceId(), false)
                    .filter(review -> participant(actor, review) || allowed(actor, target, ARTICLE_EDIT)).isPresent();
            default -> true;
        };
    }

    private void refreshMaintenance(TrustedActor actor, Scope scope) {
        String after = "";
        for (int page = 0; page < 10; page++) {
            List<Maintenance> plans = store.plans(scope, subject(actor), after);
            if (plans.isEmpty()) {
                return;
            }
            for (Maintenance plan : plans) {
                if (!allowed(actor, plan.target(), ARTICLE_READ)) {
                    continue;
                }
                notifyMaintenance(actor, plan);
            }
            after = plans.getLast().target().articleId();
        }
    }

    public void processMaintenanceReminders() {
        List<Maintenance> batch = tx.readOnly(() -> store.reminderCandidates(reminderCursor, commands.now()));
        reminderCursor = batch.isEmpty() ? "" : batch.getLast().target().articleId();
        for (Maintenance candidate : batch) {
            Target target = candidate.target();
            try {
                identities.findBySubjectId(candidate.owner())
                        .filter(principal -> principal.status() == PrincipalStatusEnum.ACTIVE)
                        .map(principal -> new TrustedActor(principal, commands.now()))
                        .ifPresent(actor -> tx.required(() -> guard.inCurrentTransaction(actor, List.of(article(target, ARTICLE_READ)), () -> {
                            store.maintenance(target, true)
                                    .filter(plan -> plan.owner().equals(subject(actor))).ifPresent(plan -> notifyMaintenance(actor, plan));
                            return null;
                        })));
            } catch (PlatformException denied) {
                // 主体、空间或文章已失权，本轮不投递。
            } catch (RuntimeException failure) {
                LOG.warn("Article maintenance reminder could not be processed", failure);
            }
        }
    }

    private void notifyMaintenance(TrustedActor actor, Maintenance plan) {
        MaintenanceView view = maintenanceView(actor, plan, false);
        if (view.state() == MaintenanceState.EXPIRED) {
            notice(subject(actor), plan.target(), NoticeKind.MAINTENANCE_DUE, null, plan.dueAt().toString());
        }
        if (view.state() == MaintenanceState.NEEDS_UPDATE || view.sourceChanged()) {
            notice(subject(actor), plan.target(), NoticeKind.SOURCE_CHANGED, null, plan.verifiedAt().toString());
        }
    }

    public void readNotice(TrustedActor actor, MarkRead input) {
        if (input.id() == null || !input.id().matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid notice");
        }
        tx.required(() -> guard.inCurrentTransaction(actor, List.of(workspace(input.scope(), WORKSPACE_READ)), () -> {
            store.readNotice(input.scope(), subject(actor), input.id(), commands.now());
            return null;
        }));
    }

    public void requestAccess(TrustedActor actor, AccessApplication input) {
        Target target = new Target(input.scope(), input.articleId());
        tx.required(() -> guard.inCurrentTransaction(actor, List.of(workspace(input.scope(), WORKSPACE_READ)), () -> {
            articles.head(input.scope().tenantId(), target.articleId(), true)
                    .filter(value -> value.view().scope().equals(input.scope()) && "ACTIVE".equals(value.state()))
                    .filter(value -> !allowed(actor, target, ARTICLE_READ))
                    .ifPresent(value -> notice(value.createdBy(), target, NoticeKind.ACCESS_REQUEST, subject(actor), subject(actor)));
            return null;
        }));
    }

    /**
     * 评论命令同事务登记已授权的提及与回复，仅返回中性通知元数据。
     */
    void commentPosted(TrustedActor actor, Target target, String threadId, String replyTo, String body, String operation) {
        if (replyTo != null && !replyTo.equals(subject(actor))) {
            notice(replyTo, target, NoticeKind.COMMENT_REPLY, threadId, operation);
        }
        for (String mention : mentions(body)) {
            if (!mention.equals(subject(actor))) {
                notice(mention, target, NoticeKind.MENTION, threadId, operation);
            }
        }
    }

    public static List<String> mentions(String body) {
        return MENTION.matcher(body).results().map(match -> match.group(1)).distinct().limit(10).toList();
    }

    private void notice(String recipient, Target target, NoticeKind kind, String reference, String fact) {
        if (!eligible(recipient, target, ARTICLE_READ, false) || personal(target.scope(), recipient).value().muted()) {
            return;
        }
        String id = ContentDigests.key(target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), recipient, kind.name(), fact);
        store.notifyOnce(new Notice(id, target.scope(), recipient, target.articleId(), kind, reference, commands.now(), null));
    }

    public WritingSettings settings(TrustedActor actor, Scope scope) {
        return tx.readOnly(() -> {
            authorization.require(actor, workspace(scope, WORKSPACE_READ));
            Versioned<Profile> personal = personal(scope, subject(actor));
            Versioned<WorkspaceTerms> terms = terms(scope);
            return new WritingSettings(personal.version(), personal.value(), terms.version(), terms.value(),
                    authorization.check(actor, workspace(scope, WORKSPACE_POLICY_WRITE)).allowed());
        });
    }

    public CommandReceipt<Changed> saveProfile(TrustedActor actor, ChangeProfile input, CommandMeta meta) {
        return saveSettings(actor, input.scope(), subject(actor), input.version(), normalizeProfile(input.profile()), Profile.class, WORKSPACE_READ, meta);
    }

    public CommandReceipt<Changed> saveTerms(TrustedActor actor, ChangeTerms input, CommandMeta meta) {
        return saveSettings(actor, input.scope(), null, input.version(), normalizeTerms(input.terms()), WorkspaceTerms.class, WORKSPACE_POLICY_WRITE, meta);
    }

    public static Profile normalizeProfile(Profile value) {
        Objects.requireNonNull(value);
        return new Profile(value.enabled(), text(value.tone(), 100, false), text(value.language(), 60, false),
                text(value.length(), 80, false), text(value.terminology(), 240, false), text(value.preserve(), 240, false), value.muted());
    }

    public static WorkspaceTerms normalizeTerms(WorkspaceTerms value) {
        Objects.requireNonNull(value);
        return new WorkspaceTerms(value.enabled(), text(value.terminology(), 240, false),
                text(value.preserve(), 240, false), text(value.sensitivityNotice(), 240, false), value.requireApprovedPublicRevision());
    }

    private <T> CommandReceipt<Changed> saveSettings(TrustedActor actor, Scope scope, String owner, long expected, T value, Class<T> type,
                                                     Action action, CommandMeta meta) {
        return change(actor, scope, meta, owner == null ? "article:terms:save" : "article:profile:save",
                List.of(expected, value), List.of(workspace(scope, action)), operation -> {
                    long version = store.profile(scope, owner, type, true).map(Versioned::version).orElse(0L);
                    expect(version == expected);
                    expect(store.saveProfile(scope, owner, version, value));
                    return new Changed(owner == null ? "workspace" : "personal", version + 1);
                });
    }

    /**
     * 仅使用本次明确选择的个人偏好，空间术语优先。
     */
    public String guidance(TrustedActor actor, Scope scope, boolean personalRequested) {
        return formatGuidance(settings(actor, scope), personalRequested);
    }

    public static String formatGuidance(WritingSettings settings, boolean personalRequested) {
        List<String> parts = new ArrayList<>();
        WorkspaceTerms terms = settings.terms();
        if (terms.enabled()) {
            parts.add("空间术语（冲突时优先）：" + terms.terminology() + "。保留：" + terms.preserve());
        }
        Profile personal = settings.personal();
        if (personalRequested && personal.enabled()) {
            parts.add("个人写作偏好：语气 " + personal.tone() + "；语言 " + personal.language() + "；篇幅 " + personal.length()
                    + "；术语 " + personal.terminology() + "；保留 " + personal.preserve());
        }
        return parts.isEmpty() ? null : String.join("\n", parts);
    }

    private Versioned<Profile> personal(Scope scope, String owner) {
        return store.profile(scope, owner, Profile.class, false).orElse(new Versioned<>(0, EMPTY_PROFILE));
    }

    private Versioned<WorkspaceTerms> terms(Scope scope) {
        return terms(scope, false);
    }

    /**
     * 审阅要求只约束新发布的固定修订。
     */
    public void requirePublicReview(Target target, long revision, boolean current) {
        if (terms(target.scope(), current).value().requireApprovedPublicRevision() && !store.approved(target, revision, current)) {
            throw new ArticleFailure(REVIEW_REQUIRED);
        }
    }

    private Versioned<WorkspaceTerms> terms(Scope scope, boolean current) {
        return store.profile(scope, null, WorkspaceTerms.class, current).orElse(new Versioned<>(0, EMPTY_TERMS));
    }

    private CommandReceipt<Changed> change(TrustedActor actor, Scope scope, CommandMeta meta, String kind, Object body,
                                           List<AccessRequest> checks, Function<String, Changed> work) {
        return commands.execute(actor, scope, meta, kind, ArticleGovernance.CHANGE_SCHEMA, Changed.class, List.of(CanonicalJson.digest(body)),
                checks, value -> {
                }, operation -> {
                    Changed value = work.apply(operation);
                    return new Result<>(value, value.version());
                });
    }

    private <T> T withRecipient(TrustedActor actor, String recipient, Supplier<T> work) {
        if (recipient == null) {
            return work.get();
        }
        return tx.required(() -> {
            grants.prepareSubjects(actor, List.of(recipient));
            return work.get();
        });
    }

    private boolean eligible(String subject, Target target, Action action, boolean current) {
        Optional<TrustedActor> actor = (current ? identities.findCurrentBySubjectId(subject) : identities.findBySubjectId(subject))
                .filter(principal -> principal.status() == PrincipalStatusEnum.ACTIVE)
                .map(principal -> new TrustedActor(principal, commands.now()));
        if (actor.isEmpty()) {
            return false;
        }
        if (!current) {
            return allowed(actor.get(), target, ARTICLE_READ) && allowed(actor.get(), target, action);
        }
        authorization.requireInCurrentTransaction(actor.get(), article(target, ARTICLE_READ));
        authorization.requireInCurrentTransaction(actor.get(), article(target, action));
        return true;
    }

    private void requireRecipient(String subject, Target target, Action action) {
        if (!eligible(subject, target, action, true)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
    }

    private void requireRead(TrustedActor actor, Target target) {
        if (!allowed(actor, target, ARTICLE_READ)) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    private boolean allowed(TrustedActor actor, Target target, Action action) {
        return authorization.check(actor, article(target, action)).allowed();
    }

    private Head head(Target target, boolean lock) {
        return articles.head(target.scope().tenantId(), target.articleId(), lock)
                .filter(value -> value.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private RevisionData fixed(Fixed fixed) {
        RevisionData revision = articles.revision(fixed.target(), fixed.revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (fixed.nodeId() != null && ArticleAnchors.nodeText(revision.view().document().canonicalJson(), fixed.nodeId()) == null) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        return revision;
    }

    private boolean hasNode(Fixed fixed, long revisionNo) {
        return fixed.nodeId() == null || articles.revision(fixed.target(), revisionNo)
                .map(revision -> ArticleAnchors.hasNode(revision.view().document().canonicalJson(), fixed.nodeId())).orElse(false);
    }

    private static boolean participant(TrustedActor actor, Review review) {
        return subject(actor).equals(review.requester()) || subject(actor).equals(review.reviewer());
    }

    private static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }

    private static AccessRequest article(Target target, Action action) {
        return new AccessRequest(target.scope(), new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId()), action, "article-governance");
    }

    private static AccessRequest workspace(Scope scope, Action action) {
        return new AccessRequest(scope, new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId()), action, "article-governance");
    }

    private static String text(String value, int max, boolean required) {
        String result = value == null ? "" : value.strip();
        if (result.length() > max || required && result.isEmpty()) {
            throw new IllegalArgumentException("Invalid text");
        }
        return result;
    }
}
