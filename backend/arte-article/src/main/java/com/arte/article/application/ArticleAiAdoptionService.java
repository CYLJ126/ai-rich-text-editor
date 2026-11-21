package com.arte.article.application;

import com.arte.ainew.api.entry.ChatResultEvidenceService;
import com.arte.ainew.api.entry.PreparedActionService.Status;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.article.contract.ArticleAi.*;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.*;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAiStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.CommandReceiptStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleAiService.*;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 预览并将已确认的 AI 提案保存为正文、草稿或新文章。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public final class ArticleAiAdoptionService {

    public static final String COMMAND = "article:ai:adopt";
    public static final String SECTION_COMMAND = "article:section:summary";
    public static final String SECTION_SCHEMA = "article:section-summary:v1";
    public static final String SCHEMA = "article:ai-adopt:v1";
    public static final String UNDO_COMMAND = "article:ai:undo-continuation";
    public static final String CHAT_COMMAND = "article:chat:adopt";
    private ChatResultEvidenceService chatResults;
    private Clock proposalClock;
    private final ReactiveAdoptions reactiveAdoptions;

    /**
     * AI 采纳回执及正文章节摘要的响应式持久化。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 09:33 ✾
     */
    public interface ReactiveAdoptions {
        Mono<StoredCommandReceipt> adoptionReceipt(TrustedActor actor, Target target, String command, String key);

        Mono<Void> requireLinked(TrustedActor actor, ArticleChatProposal.Locate locate);

        Mono<Void> saveChatProposal(TrustedActor actor, Target target, String proposalId, ArticleChatProposal.Fixed fixed);

        Mono<ArticleChatProposal.Fixed> chatProposal(TrustedActor actor, ArticleChatProposal.Confirm input);

        Mono<ArticleChatProposal.Availability> chatAvailability(TrustedActor actor, Target target, ChatResultEvidenceService.Evidence evidence);

        Mono<ArticleChatProposal.Preview> previewChat(TrustedActor actor, ArticleChatProposal.Prepare input, ChatResultEvidenceService.Evidence evidence);

        Mono<CommandReceipt<Adopted>> applyAdoption(TrustedActor actor, Authentication authentication, Apply input, CommandMeta meta,
                                                    ArticleAiService.Evidence evidence);

        Mono<CommandReceipt<Adopted>> undoAdoption(TrustedActor actor, Authentication authentication, Undo input, CommandMeta meta);

        Mono<CommandReceipt<Adopted>> applyChatAdoption(TrustedActor actor, Authentication authentication, ArticleChatProposal.Confirm input,
                                                       CommandMeta meta, ArticleChatProposal.Fixed fixed, ChatResultEvidenceService.Evidence evidence,
                                                       Supplier<Mono<Void>> verifyEvidence);

        Mono<Optional<SectionSummary>> section(TrustedActor actor, Target target, Base base, String heading);

        Mono<CommandReceipt<SectionSummary>> saveSection(TrustedActor actor, SaveSection input, CommandMeta meta);
    }

    public ArticleAiAdoptionService publicChat(ChatResultEvidenceService chatResults, Clock clock) {
        if (reactiveAdoptions == null) store.verifyChatProposalSchema();
        this.chatResults = java.util.Objects.requireNonNull(chatResults);
        this.proposalClock = java.util.Objects.requireNonNull(clock);
        return this;
    }

    private final ArticleAiService ai;
    private final ArticleAiStore store;
    private final ArticleWritingService writing;
    private final ArticleJdbcStore articles;
    private final ArticleDocumentCodec codec;
    private final ArticleAiContextAdapter sources;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final JdbcTransactionRunner tx;
    private final DefaultCommandExecutor commands;
    private final CommandReceiptStore receipts;

    public ArticleAiAdoptionService(ArticleAiService ai, ArticleAiStore store, ArticleWritingService writing, ArticleJdbcStore articles, ArticleDocumentCodec codec,
                                    ArticleAiContextAdapter sources, AuthorizationService authorization, WorkspaceWriteGuard guard,
                                    JdbcTransactionRunner tx, DefaultCommandExecutor commands, CommandReceiptStore receipts) {
        this(ai, store, writing, articles, codec, sources, authorization, guard, tx, commands, receipts, null);
    }

    public ArticleAiAdoptionService(ArticleAiService ai, ReactiveAdoptions adoptions) {
        this(ai, null, null, null, null, null, null, null, null, null, null, java.util.Objects.requireNonNull(adoptions));
    }

    private ArticleAiAdoptionService(ArticleAiService ai, ArticleAiStore store, ArticleWritingService writing, ArticleJdbcStore articles,
                                     ArticleDocumentCodec codec, ArticleAiContextAdapter sources, AuthorizationService authorization,
                                     WorkspaceWriteGuard guard, JdbcTransactionRunner tx, DefaultCommandExecutor commands,
                                     CommandReceiptStore receipts, ReactiveAdoptions reactiveAdoptions) {
        this.ai = ai;
        this.store = store;
        this.writing = writing;
        this.articles = articles;
        this.codec = codec;
        this.sources = sources;
        this.authorization = authorization;
        this.guard = guard;
        this.tx = tx;
        this.commands = commands;
        this.receipts = receipts;
        this.reactiveAdoptions = reactiveAdoptions;
    }

    public Mono<CommandReceipt<Adopted>> adopt(TrustedActor actor, Authentication auth, Apply input, CommandMeta meta) {
        return lookupReceipt(actor, input.target(), COMMAND, meta.operationKey()).flatMap(previous -> {
            if (!previous.requestDigest().equals(DefaultCommandExecutor.digest(fields(input)))) {
                return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
            }
            return Mono.just(checkedReceipt(actor, input.target(), previous));
        }).switchIfEmpty(Mono.defer(() -> ai.evidence(actor, auth, input.target(), input.invocationId())
                .flatMap(evidence -> reactiveAdoptions == null ? database(() -> apply(actor, input, meta, evidence))
                        : reactiveAdoptions.applyAdoption(actor, auth, input, meta, evidence))));
    }

    public Mono<CommandReceipt<Adopted>> undo(TrustedActor actor, Undo input) {
        return undo(actor, null, input);
    }

    public Mono<CommandReceipt<Adopted>> undo(TrustedActor actor, Authentication authentication, Undo input) {
        Target target = input.target();
        String key = ContentDigests.key("article-ai-undo", input.adoptionKey());
        var meta = new CommandMeta(key, java.util.UUID.randomUUID().toString());
        if (reactiveAdoptions != null) return reactiveAdoptions.undoAdoption(actor, authentication, input, meta);
        return database(() -> tx.required(() -> guard.inCurrentTransaction(actor, List.of(read(target), edit(target)), () ->
                commands.execute(actor, meta, scope(target), UNDO_COMMAND, SCHEMA, Adopted.class,
                        List.of(target.articleId(), input.adoptionKey()), () -> {
                        },
                        existing -> requireReceiptTarget(actor, target, existing, true), operation -> {
                            var original = visibleReceipt(actor, target, previous(actor, target, input.adoptionKey())
                                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND))).value();
                            if (original.continuation() == null || !target.equals(original.target()))
                                throw new ArticleFailure(AI_PROPOSAL_NOT_READY);
                            var written = reverseContinuation(actor, input, original,
                                    new CommandMeta(ContentDigests.key("article-ai-undo-write", operation), meta.traceId()));
                            var result = reversedContinuation(original, written, documentDigest(actor, written));
                            return new DefaultCommandExecutor.Result<>(result,
                                    written.draftRevision() == null ? written.articleVersion() : written.draftRevision());
                        }))));
    }

    private Applied reverseContinuation(TrustedActor actor, Undo input, Adopted original, CommandMeta meta) {
        Target target = input.target();
        var head = articles.head(target.scope().tenantId(), target.articleId(), true)
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
        Base base = new Base(head.articleVersion(), head.revisionNo(), null, null);
        if (original.draftId() != null) {
            var draft = articles.draft(target, original.draftId(), subject(actor), true)
                    .filter(value -> "EDITING".equals(value.draft().state())
                            && input.editorInstance() != null && input.editorInstance().equals(value.editorInstance()))
                    .orElseThrow(() -> new ArticleFailure(DRAFT_CONFLICT)).draft();
            base = new Base(draft.baseArticleVersion(), draft.baseRevision(), draft.draftId(), draft.draftRevision());
        }
        String canonical = ai.base(actor, target, base, true);
        DocumentInput document = validated(inverseContinuationDocument(canonical, original.continuation()));
        if (base.draftId() != null) {
            var result = writing.syncDraft(actor, new SyncDraft(meta, target.scope(), target.articleId(), base.draftId(),
                    input.editorInstance(), base.draftRevision(), base.articleVersion(), base.revisionNo(), document)).value();
            return new Applied(target, result.baseArticleVersion(), result.baseRevision(), result.draftId(), result.draftRevision());
        }
        var result = writing.save(actor, new Save(meta, target.scope(), target.articleId(), base.articleVersion(),
                SaveReason.MANUAL_SAVE, head.title(), document)).value();
        return new Applied(target, result.articleVersion(), result.revisionNo(), null, null);
    }

    public static DocumentInput inverseContinuationDocument(String canonical, ContinuationChange change) {
        return ArticleAiDocument.removeContinuation(canonical, change.nodeId(), change.insertedText(), change.preceding());
    }

    public static Adopted reversedContinuation(Adopted original, Applied written, String documentDigest) {
        return new Adopted(original.invocationId(), original.resultVersion(), original.resultDigest(), original.fragmentDigest(), documentDigest,
                false, Destination.EDITOR, original.target(), written.target(), written.articleVersion(), written.revision(), written.draftId(),
                written.draftRevision(), List.of(), "CONTINUATION_REVERSED");
    }

    public Mono<CommandReceipt<Adopted>> receipt(TrustedActor actor, Target target, String key) {
        return lookupReceipt(actor, target, COMMAND, key)
                .map(stored -> checkedReceipt(actor, target, stored))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    public Mono<ArticleChatProposal.Availability> chatAvailability(TrustedActor actor, Authentication auth, ArticleChatProposal.Locate locate) {
        return chatEvidence(actor, auth, locate).flatMap(checked -> reactiveAdoptions == null
                ? database(() -> tx.readOnly(() -> availability(actor, locate.target(), checked.evidence())))
                : reactiveAdoptions.chatAvailability(actor, locate.target(), checked.evidence()));
    }

    public Mono<ArticleChatProposal.Preview> prepareChat(TrustedActor actor, Authentication auth, ArticleChatProposal.Prepare input) {
        var target = input.locate().target();
        return chatEvidence(actor, auth, input.locate()).flatMap(checked -> reactiveAdoptions == null
                        ? database(() -> tx.readOnly(() -> prepareChatPreview(actor, input, checked.evidence())))
                        : reactiveAdoptions.previewChat(actor, input, checked.evidence()))
                .flatMap(preview -> saveChatProposal(actor, target, preview).thenReturn(preview));
    }

    private ArticleChatProposal.Preview prepareChatPreview(TrustedActor actor, ArticleChatProposal.Prepare input, ChatResultEvidenceService.Evidence evidence) {
        var target = input.locate().target();
        requireChatAction(actor, target, input.action(), evidence);
        String canonical = input.base() == null ? null : ai.base(actor, target, input.base(), false);
        String existingSummary = input.action() != ArticleChatProposal.Action.SUMMARY ? null
                : articles.revision(target, input.base().revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().metadata().summary();
        return buildChatPreview(input, evidence, canonical, existingSummary, UUID.randomUUID().toString(), proposalClock.instant().plusSeconds(900));
    }

    public static ArticleChatProposal.Preview buildChatPreview(ArticleChatProposal.Prepare input, ChatResultEvidenceService.Evidence evidence,
                                                               String canonical, String existingSummary, String id, Instant expires) {
        String original = existingSummary;
        if (input.range() != null) {
            var range = input.range();
            original = ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to());
            if (original == null || !ArticleAiDocument.supportsRange(canonical, range.nodeId())) throw new ArticleFailure(STALE_ANCHOR);
        }
        var fixed = new ArticleChatProposal.Fixed(input, evidence.result(),
                canonical == null ? null : ContentDigests.sha256(canonical), expires);
        return new ArticleChatProposal.Preview(id, fixed, evidence.text(), original);
    }

    public Mono<CommandReceipt<Adopted>> adoptChat(TrustedActor actor, Authentication auth, ArticleChatProposal.Confirm input, CommandMeta meta) {
        requireChatEnabled();
        var target = input.target();
        var fields = List.of(CanonicalJson.digest(input));
        return lookupReceipt(actor, target, CHAT_COMMAND, meta.operationKey())
                .flatMap(previous -> {
                    if (!previous.requestDigest().equals(DefaultCommandExecutor.digest(fields)))
                        return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
                    return Mono.just(checkedReceipt(actor, target, previous));
                }).switchIfEmpty(Mono.defer(() -> lookupChatProposal(actor, input)
                        .flatMap(fixed -> chatEvidence(actor, auth, fixed.selection().locate())
                                .flatMap(checked -> reactiveAdoptions == null
                                        ? database(() -> applyChat(actor, input, meta, fields, fixed, checked))
                                        : reactiveAdoptions.applyChatAdoption(actor, auth, input, meta, fixed, checked.evidence(),
                                                () -> chatResults.requireForReactiveAdoption(checked.evidence(), checked.context()))))));
    }

    public Mono<CommandReceipt<Adopted>> chatReceipt(TrustedActor actor, Target target, String key) {
        requireChatEnabled();
        return lookupReceipt(actor, target, CHAT_COMMAND, key)
                .map(stored -> checkedReceipt(actor, target, stored))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private CommandReceipt<Adopted> applyChat(TrustedActor actor, ArticleChatProposal.Confirm input, CommandMeta meta, List<String> fields,
                                              ArticleChatProposal.Fixed fixed, ChatEvidence checked) {
        var target = input.target();
        var evidence = checked.evidence();
        var choice = fixed.selection();
        var action = choice.action();
        var gates = new ArrayList<AccessRequest>();
        gates.add(read(target));
        if (action == ArticleChatProposal.Action.NEW_ARTICLE) gates.add(create(target));
        else gates.add(edit(target));
        if (!evidence.sources().isEmpty()) gates.add(export(target));
        return tx.required(() -> guard.inCurrentTransaction(actor, gates, () -> commands.execute(actor, meta, scope(target),
                CHAT_COMMAND, SCHEMA, Adopted.class, fields, () -> {
                }, existing -> requireReceiptTarget(actor, target, existing, true), operation -> {
                    if (!fixed.equals(chatProposal(actor, input, true)) || !fixed.result().equals(evidence.result())) {
                        throw new ArticleFailure(SOURCE_CHANGED);
                    }
                    requireLinked(actor, choice.locate(), true);
                    chatResults.requireForAdoption(evidence, checked.context());
                    requirePropagation(target, evidence, true);
                    if (choice.base() != null) {
                        var canonical = ai.base(actor, target, choice.base(), true);
                        if (!fixed.targetDigest().equals(ContentDigests.sha256(canonical)))
                            throw new ArticleFailure(STALE_ANCHOR);
                    }
                    String text = chatAdoptionText(input, evidence);
                    var proposal = chatWritingProposal(choice, evidence);
                    var apply = chatAdoptionInput(input, choice, proposal);
                    var written = write(actor, apply, proposal, null, text,
                            new CommandMeta(ContentDigests.key("article-chat-adoption-write", operation), meta.traceId()));
                    var result = chatAdoptionResult(apply, proposal, written, text, documentDigest(actor, written));
                    return new DefaultCommandExecutor.Result<>(result,
                            written.draftRevision() == null ? written.articleVersion() : written.draftRevision());
                })));
    }

    public static String chatAdoptionText(ArticleChatProposal.Confirm input, ChatResultEvidenceService.Evidence evidence) {
        return ArticleAiDocument.normalize(input.edited() == null ? evidence.text() : input.edited());
    }

    public static Proposal chatWritingProposal(ArticleChatProposal.Prepare choice, ChatResultEvidenceService.Evidence evidence) {
        var task = switch (choice.action()) {
            case REPLACE -> Task.REWRITE;
            case SUMMARY -> Task.SUMMARIZE;
            default -> null;
        };
        var selection = new Selection(choice.range() == null ? Material.NONE : Material.RANGE, choice.base(),
                choice.range(), false, false, null);
        return new Proposal(evidence.query().candidate().executionId(), evidence.executionVersion(), evidence.result().contentDigest(),
                evidence.text(), null, selection, task, evidence.sources(), evidence.truncations(), null);
    }

    public static Apply chatAdoptionInput(ArticleChatProposal.Confirm input, ArticleChatProposal.Prepare choice, Proposal proposal) {
        var destination = choice.action() == ArticleChatProposal.Action.NEW_ARTICLE ? Destination.NEW_ARTICLE : Destination.EDITOR;
        return new Apply(input.target(), proposal.invocationId(), proposal.resultDigest(), destination, input.edited(), input.title(),
                input.editorInstance(), null, null);
    }

    public static Adopted chatAdoptionResult(Apply apply, Proposal proposal, Applied written, String text, String documentDigest) {
        return new Adopted(proposal.invocationId(), proposal.resultVersion(), proposal.resultDigest(), ContentDigests.sha256(text), documentDigest,
                apply.edited() != null, apply.destination(), apply.target(), written.target(), written.articleVersion(), written.revision(), written.draftId(),
                written.draftRevision(), proposal.sources(), "COPY_APPROVED");
    }

    private record ChatEvidence(ChatResultEvidenceService.Evidence evidence,
                                com.arte.ainew.common.execution.ExecutionContext context) {
    }

    private Mono<ChatEvidence> chatEvidence(TrustedActor actor, Authentication auth, ArticleChatProposal.Locate locate) {
        requireChatEnabled();
        var linked = reactiveAdoptions == null ? database(() -> tx.readOnly(() -> {
            authorization.require(actor, read(locate.target()));
            requireLinked(actor, locate, false);
            return Boolean.TRUE;
        })).then() : reactiveAdoptions.requireLinked(actor, locate);
        return linked.then(Mono.defer(() -> ai.readContext(auth, locate.target(), true, current -> {
            sameActor(actor, current);
            return chatResults.find(locate.candidate(), current).map(evidence -> new ChatEvidence(evidence, current));
        })));
    }

    private void requireChatEnabled() {
        if (chatResults == null) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    private void requireLinked(TrustedActor actor, ArticleChatProposal.Locate locate, boolean current) {
        var target = locate.target();
        if (store.linkedArticle(subject(actor), target.scope(), locate.candidate().conversationId(), current)
                .filter(target.articleId()::equals).isEmpty()) throw new ArticleFailure(NOT_FOUND);
    }

    private ArticleChatProposal.Fixed chatProposal(TrustedActor actor, ArticleChatProposal.Confirm input, boolean current) {
        return store.chatProposal(subject(actor), input.target(), input.proposalId(), current)
                .orElseThrow(() -> new ArticleFailure(AI_OPERATION_EXPIRED));
    }

    private Mono<Void> saveChatProposal(TrustedActor actor, Target target, ArticleChatProposal.Preview preview) {
        if (reactiveAdoptions != null) return reactiveAdoptions.saveChatProposal(actor, target, preview.proposalId(), preview.fixed());
        return Mono.fromRunnable(() -> store.saveChatProposal(subject(actor), target, preview.proposalId(), preview.fixed()))
                .subscribeOn(Schedulers.boundedElastic()).then();
    }

    private Mono<ArticleChatProposal.Fixed> lookupChatProposal(TrustedActor actor, ArticleChatProposal.Confirm input) {
        return reactiveAdoptions == null ? database(() -> chatProposal(actor, input, false)) : reactiveAdoptions.chatProposal(actor, input);
    }

    private ArticleChatProposal.Availability availability(TrustedActor actor, Target target, ChatResultEvidenceService.Evidence evidence) {
        if (evidence.adoption() != ChatResultEvidenceService.Adoption.ELIGIBLE)
            return new ArticleChatProposal.Availability(List.of(), evidence.adoption().name());
        if (!canPropagate(target, evidence, false) || !evidence.sources().isEmpty() && !allowed(actor, export(target)))
            return new ArticleChatProposal.Availability(List.of(), PROPAGATION_DENIED.name());
        return availableChatActions(allowed(actor, edit(target)), allowed(actor, create(target)));
    }

    public static ArticleChatProposal.Availability availableChatActions(boolean edit, boolean create) {
        var actions = new ArrayList<ArticleChatProposal.Action>();
        if (edit) {
            actions.add(ArticleChatProposal.Action.APPEND);
            actions.add(ArticleChatProposal.Action.REPLACE);
            actions.add(ArticleChatProposal.Action.SUMMARY);
        }
        if (create) actions.add(ArticleChatProposal.Action.NEW_ARTICLE);
        return new ArticleChatProposal.Availability(List.copyOf(actions), actions.isEmpty() ? ACCESS_DENIED.name() : null);
    }

    private void requireChatAction(TrustedActor actor, Target target, ArticleChatProposal.Action action, ChatResultEvidenceService.Evidence evidence) {
        var available = availability(actor, target, evidence);
        if (!available.actions().contains(action)) throw new ArticleFailure(PROPAGATION_DENIED);
    }

    private boolean allowed(TrustedActor actor, AccessRequest request) {
        return authorization.check(actor, request).allowed();
    }

    private void requirePropagation(Target target, ChatResultEvidenceService.Evidence evidence, boolean current) {
        if (!canPropagate(target, evidence, current)) throw new ArticleFailure(PROPAGATION_DENIED);
    }

    private boolean canPropagate(Target target, ChatResultEvidenceService.Evidence evidence, boolean current) {
        if (evidence.adoption() != ChatResultEvidenceService.Adoption.ELIGIBLE) return false;
        if (evidence.sources().isEmpty()) return true;
        // This path only creates copies of explicitly exportable formal content from the linked article.
        return sameArticleFormalSources(target, evidence) && articles.head(target.scope().tenantId(), target.articleId(), current)
                .filter(head -> "UNRESTRICTED".equals(head.restriction())).isPresent();
    }

    public static boolean sameArticleFormalSources(Target target, ChatResultEvidenceService.Evidence evidence) {
        return evidence.sources().stream().allMatch(source -> {
            var ref = source.resource();
            return "article".equals(ref.resourceType()) && target.articleId().equals(ref.resourceId())
                    && ref.draftId() == null && ArticleCollectionQa.qualifier(ref.rangeRef()) == null;
        });
    }

    private static AccessRequest create(Target target) {
        return new AccessRequest(target.scope(), new ResourceRef(target.scope().tenantId(), WORKSPACE, target.scope().workspaceId()),
                ARTICLE_CREATE, "article-chat-adoption");
    }

    private static AccessRequest export(Target target) {
        return new AccessRequest(target.scope(), read(target).resource(), ARTICLE_EXPORT, "article-chat-adoption");
    }

    public Mono<Optional<SectionSummary>> section(TrustedActor actor, Target target, Base base, String heading) {
        ArticleContracts.resourceId(heading);
        if (reactiveAdoptions != null) return reactiveAdoptions.section(actor, target, base, heading);
        return database(() -> tx.readOnly(() -> {
            authorization.require(actor, read(target));
            String digest = sectionDigest(actor, target, base, heading, false);
            return store.section(target, heading, base.revisionNo()).map(value -> new SectionSummary(heading,
                    value.revisionNo(), value.sectionDigest(), value.summary(), !value.sectionDigest().equals(digest)));
        }));
    }

    public Mono<CommandReceipt<SectionSummary>> saveSection(TrustedActor actor, SaveSection input, CommandMeta meta) {
        if (reactiveAdoptions != null) return reactiveAdoptions.saveSection(actor, input, meta);
        Target target = input.target();
        return database(() -> tx.required(() -> guard.inCurrentTransaction(actor, List.of(read(target), edit(target)), () ->
                commands.execute(actor, meta, scope(target), SECTION_COMMAND, SECTION_SCHEMA, SectionSummary.class,
                        List.of(CanonicalJson.digest(input)), () -> {
                        }, previous -> authorization.requireInCurrentTransaction(actor, read(target)),
                        ignored -> new DefaultCommandExecutor.Result<>(persistSection(actor, target, input.base(), input.headingId(), input.summary()),
                                input.base().revisionNo())))));
    }

    private SectionSummary persistSection(TrustedActor actor, Target target, Base base, String heading, String text) {
        String digest = sectionDigest(actor, target, base, heading, true);
        String summary = com.arte.ainew.common.validation.ContractChecks.text(text, "section summary", 4000);
        SectionSummary saved = new SectionSummary(heading, base.revisionNo(), digest, summary, false);
        store.saveSection(target, saved, java.time.Instant.now());
        return saved;
    }

    private String sectionDigest(TrustedActor actor, Target target, Base base, String heading, boolean current) {
        requireFormalSection(base);
        return sectionDigest(ai.base(actor, target, base, current), heading);
    }

    public static void requireFormalSection(Base base) {
        if (base == null || base.draftId() != null) {
            throw new IllegalArgumentException("Section summary requires a formal revision");
        }
    }

    public static String sectionDigest(String canonical, String heading) {
        String section = ArticleSections.canonical(canonical, heading);
        if (section == null) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        return ContentDigests.sha256(section);
    }

    private CommandReceipt<Adopted> apply(TrustedActor actor, Apply input, CommandMeta meta, ArticleAiService.Evidence evidence) {
        ArticleAiService.Proposal proposal = evidence.proposal();
        String text = adoptionText(input, proposal);
        Target target = input.target();
        List<ResourceVersionRef> refs = adoptionReferences(input, proposal);
        List<AccessRequest> gates = new ArrayList<>();
        gates.add(read(target));
        if (input.destination() == Destination.NEW_ARTICLE) {
            gates.add(new AccessRequest(target.scope(), new com.arte.core.pojo.access.ResourceRef(target.scope().tenantId(), WORKSPACE,
                    target.scope().workspaceId()), ARTICLE_CREATE, "article-ai-adoption"));
        } else if (input.destination() == Destination.EXISTING_ARTICLE) {
            gates.add(read(input.existing()));
            gates.add(edit(input.existing()));
        } else {
            gates.add(edit(target));
        }
        if (!refs.isEmpty()) {
            gates.add(new AccessRequest(target.scope(), read(target).resource(), ARTICLE_EXPORT, "article-ai-propagation"));
        }
        return tx.required(() -> guard.inCurrentTransaction(actor, gates, () -> commands.execute(actor, meta,
                scope(target), COMMAND, SCHEMA, Adopted.class, fields(input), () -> {
                },
                existing -> requireReceiptTarget(actor, target, existing, true), operation -> {
                    if (!refs.isEmpty()) {
                        sources.requireInCurrentTransaction(refs, ResourceContextAdapter.Purpose.REPLAY, evidence.context());
                    }
                    if (input.destination() == Destination.NEW_ARTICLE && !refs.isEmpty()
                            && (refs.stream().anyMatch(ref -> ref.draftId() != null)
                            || articles.head(target.scope().tenantId(), target.articleId(), true)
                            .filter(head -> "UNRESTRICTED".equals(head.restriction())).isEmpty())) {
                        throw new ArticleFailure(PROPAGATION_DENIED);
                    }
                    Applied written = write(actor, input, proposal, evidence.row().plan().target(), text,
                            new CommandMeta(ContentDigests.key("article-ai-adoption-write", operation), meta.traceId()));
                    Adopted result = adoptionResult(input, evidence, written, text, documentDigest(actor, written));
                    return new DefaultCommandExecutor.Result<>(result,
                            written.draftRevision() == null ? written.articleVersion() : written.draftRevision());
                })));
    }

    public static String adoptionText(Apply input, ArticleAiService.Proposal proposal) {
        if (input.translationPlacement() != null && (proposal.task() != Task.TRANSLATE
                || input.destination() != Destination.EDITOR || proposal.selection().range() == null)) {
            throw new IllegalArgumentException("Translation placement requires an editor translation with a fixed range");
        }
        if (proposal.resultStatus() != null && proposal.resultStatus() != Status.VALID
                && (proposal.rawResult() == null || input.edited() == null)) throw new ArticleFailure(AI_PROPOSAL_NOT_READY);
        if (proposal.resultDigest() == null || !proposal.resultDigest().equals(input.resultDigest())) {
            throw new ArticleFailure(SOURCE_CHANGED);
        }
        return selectedText(input, proposal);
    }

    public static List<ResourceVersionRef> adoptionReferences(Apply input, ArticleAiService.Proposal proposal) {
        var refs = proposal.sources().stream().map(source -> source.resource()).distinct().toList();
        if (!refs.isEmpty() && input.destination() == Destination.EXISTING_ARTICLE
                || refs.stream().anyMatch(ref -> !input.target().articleId().equals(ref.resourceId()) || !"article".equals(ref.resourceType()))) {
            throw new ArticleFailure(PROPAGATION_DENIED);
        }
        return refs;
    }

    public static Adopted adoptionResult(Apply input, ArticleAiService.Evidence evidence, Applied written, String text, String documentDigest) {
        var proposal = evidence.proposal();
        var continuation = evidence.row().plan().prepared() != null && proposal.task() == Task.CONTINUE
                && input.destination() == Destination.EDITOR ? continuationChange(proposal, text) : null;
        return new Adopted(proposal.invocationId(), proposal.resultVersion(), proposal.resultDigest(), ContentDigests.sha256(text),
                documentDigest, input.edited() != null, input.destination(), input.target(), written.target(), written.articleVersion(),
                written.revision(), written.draftId(), written.draftRevision(), proposal.sources(),
                proposal.resultStatus() == Status.INVALID_OUTPUT ? "MANUAL_EXTRACTION" : "COPY_APPROVED", continuation);
    }

    private static String selectedText(Apply input, ArticleAiService.Proposal proposal) {
        if (proposal.task() == Task.TITLE && proposal.resultStatus() != null) {
            Integer candidate = input.titleCandidate();
            if (proposal.resultStatus() != Status.VALID || candidate == null || candidate >= proposal.titles().size())
                throw new ArticleFailure(AI_PROPOSAL_NOT_READY);
            if (input.edited() != null || input.title() != null || proposal.selection().base().draftId() != null
                    || input.destination() != Destination.EDITOR && input.destination() != Destination.FORMAL) {
                throw new IllegalArgumentException("Invalid title adoption");
            }
            return proposal.titles().get(candidate);
        }
        if (input.titleCandidate() != null) throw new IllegalArgumentException("Unexpected title candidate");
        return ArticleAiDocument.normalize(input.edited() == null ? proposal.text() : input.edited());
    }

    private static ContinuationChange continuationChange(ArticleAiService.Proposal proposal, String text) {
        String original = proposal.originalText();
        String anchor = original.substring(original.offsetByCodePoints(original.length(),
                -Math.min(24, original.codePointCount(0, original.length()))));
        return new ContinuationChange(proposal.selection().range().nodeId(),
                ArticleAiDocument.continuationInsertion(original, text), anchor);
    }

    /**
     * 保存 AI 提案后对应的文章或草稿位置。
     *
     * @param target         本次操作的目标文章或资源
     * @param articleVersion 文章资源版本
     * @param revision       本次读取或操作的修订
     * @param draftId        私有草稿标识
     * @param draftRevision  私有草稿修订号
     */
    public record Applied(Target target, long articleVersion, long revision, String draftId, Long draftRevision) {
    }

    private Applied write(TrustedActor actor, Apply input, ArticleAiService.Proposal proposal, ResourceVersionRef fixed, String text, CommandMeta meta) {
        Target target = input.target();
        if (input.destination() == Destination.NEW_ARTICLE) {
            SaveReceipt receipt = writing.create(actor, new Create(meta, target.scope(), null,
                    input.title() == null ? "AI 写作成果" : input.title(), validated(ArticleAiDocument.fresh(text)))).value();
            return new Applied(new Target(target.scope(), receipt.articleId()), receipt.articleVersion(), receipt.revisionNo(), null, null);
        }
        if (input.destination() == Destination.EXISTING_ARTICLE) {
            Target existing = input.existing();
            Base base = input.existingBase();
            String canonical = ai.base(actor, existing, base, true);
            ArticleWriting.Summary head = articles.head(existing.scope().tenantId(), existing.articleId(), true)
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
            SaveReceipt receipt = writing.save(actor, new Save(meta, existing.scope(), existing.articleId(), base.articleVersion(), SaveReason.MANUAL_SAVE,
                    head.title(), validated(ArticleAiDocument.append(canonical, text)))).value();
            return new Applied(existing, receipt.articleVersion(), receipt.revisionNo(), null, null);
        }
        Base base = proposal.selection().base();
        String canonical = ai.base(actor, target, base, true);
        if (fixed != null && !fixed.contentDigest().equals(ContentDigests.sha256(canonical))) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        ArticleWriting.Summary head = articles.head(target.scope().tenantId(), target.articleId(), true).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
        if (proposal.task() == Task.SECTION_SUMMARY && input.destination() != Destination.PRIVATE_DRAFT) {
            persistSection(actor, target, base, proposal.selection().headingId(), text);
            return new Applied(target, base.articleVersion(), base.revisionNo(), null, null);
        }
        if ((proposal.task() == Task.SUMMARIZE || proposal.task() == Task.TITLE) && base.draftId() == null
                && input.destination() != Destination.PRIVATE_DRAFT) {
            Metadata existing = articles.revision(target, base.revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().metadata();
            SaveReceipt summary = writing.updateMetadata(actor, meta, target, base.articleVersion(),
                    proposal.task() == Task.TITLE ? text : head.title(),
                    proposal.task() == Task.TITLE ? existing : new Metadata(text, existing.cover(), existing.articleType(),
                            existing.coverAttachmentId())).value();
            return new Applied(target, summary.articleVersion(), summary.revisionNo(), null, null);
        }
        DocumentInput document = validated(adoptionDocument(input, proposal, canonical, text));
        if (input.destination() == Destination.PRIVATE_DRAFT) {
            ArticleWriting.DraftReceipt receipt = writing.createDraft(actor, meta, target, editorInstance(input), base.articleVersion(), base.revisionNo(), document).value();
            return new Applied(target, receipt.baseArticleVersion(), receipt.baseRevision(), receipt.draftId(), receipt.draftRevision());
        }
        if (base.draftId() != null) {
            ArticleWriting.DraftReceipt receipt = writing.syncDraft(actor, new SyncDraft(meta, target.scope(), target.articleId(), base.draftId(), editorInstance(input),
                    base.draftRevision(), base.articleVersion(), base.revisionNo(), document)).value();
            if (input.destination() == Destination.EDITOR) {
                return new Applied(target, receipt.baseArticleVersion(), receipt.baseRevision(), receipt.draftId(), receipt.draftRevision());
            }
            SaveReceipt formal = writing.commitDraft(actor, new CommandMeta(ContentDigests.key("commit", meta.operationKey()), meta.traceId()),
                    target, base.draftId(), receipt.draftRevision(), base.articleVersion()).value();
            return new Applied(target, formal.articleVersion(), formal.revisionNo(), null, null);
        }
        SaveReceipt formal = writing.save(actor, new Save(meta, target.scope(), target.articleId(), base.articleVersion(), SaveReason.MANUAL_SAVE,
                head.title(), document)).value();
        return new Applied(target, formal.articleVersion(), formal.revisionNo(), null, null);
    }

    public static DocumentInput adoptionDocument(Apply input, ArticleAiService.Proposal proposal, String canonical, String text) {
        Range range = proposal.task() != null && proposal.task().editsRange() ? proposal.selection().range() : null;
        return input.translationPlacement() != null
                ? ArticleAiDocument.translate(canonical, range, input.translationPlacement(), text)
                : proposal.task() != null && proposal.task().insertsAtCursor()
                ? ArticleAiDocument.insertAtCursor(canonical, proposal.selection().insertion(), proposal.task() == Task.INLINE_COMPLETE, text)
                : proposal.task() == Task.OUTLINE && proposal.resultStatus() != null
                ? ArticleAiDocument.insertOutline(canonical, proposal.selection(), text)
                : range == null ? ArticleAiDocument.append(canonical, text)
                : ArticleAiDocument.replace(canonical, range, proposal.task() == Task.CONTINUE, text);
    }

    public static DocumentInput newAdoptionDocument(String text) {
        return ArticleAiDocument.fresh(text);
    }

    public static DocumentInput appendAdoptionDocument(String canonical, String text) {
        return ArticleAiDocument.append(canonical, text);
    }

    private String documentDigest(TrustedActor actor, Applied written) {
        if (written.draftId() != null) {
            return articles.draft(written.target(), written.draftId(), subject(actor), true)
                    .map(draft -> ContentDigests.sha256(draft.document().canonicalJson()))
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        }
        return articles.revision(written.target(), written.revision()).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).digest();
    }

    private DocumentInput validated(DocumentInput document) {
        return new DocumentInput(document.schemaVersion(), codec.validate(document).json());
    }

    public static String editorInstance(Apply input) {
        if (input.editorInstance() == null) {
            throw new IllegalArgumentException("Editor instance required for draft");
        }
        return input.editorInstance();
    }

    private Optional<StoredCommandReceipt> previous(TrustedActor actor, Target target, String key) {
        return receipts.find(new CommandIdentity(subject(actor), scope(target), COMMAND, key));
    }

    private Mono<StoredCommandReceipt> lookupReceipt(TrustedActor actor, Target target, String command, String key) {
        if (reactiveAdoptions != null) return reactiveAdoptions.adoptionReceipt(actor, target, command, key);
        return database(() -> receipts.find(new CommandIdentity(subject(actor), scope(target), command, key)))
                .flatMap(Mono::justOrEmpty);
    }

    private CommandReceipt<Adopted> checkedReceipt(TrustedActor actor, Target target, StoredCommandReceipt stored) {
        return reactiveAdoptions == null ? visibleReceipt(actor, target, stored) : typedReceipt(stored);
    }

    private CommandReceipt<Adopted> visibleReceipt(TrustedActor actor, Target target, StoredCommandReceipt stored) {
        var receipt = typedReceipt(stored);
        requireReceiptTarget(actor, target, receipt.value(), false);
        return receipt;
    }

    @SuppressWarnings("unchecked")
    private static CommandReceipt<Adopted> typedReceipt(StoredCommandReceipt stored) {
        if (!SCHEMA.equals(stored.resultSchema()) || !(stored.receipt().value() instanceof Adopted)) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
        return (CommandReceipt<Adopted>) stored.receipt();
    }

    private void requireReceiptTarget(TrustedActor actor, Target target, Adopted adopted, boolean current) {
        if (!target.equals(adopted.originalTarget()) || !target.scope().equals(adopted.target().scope())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        if (current) {
            authorization.requireInCurrentTransaction(actor, read(target));
            authorization.requireInCurrentTransaction(actor, read(adopted.target()));
        } else {
            authorization.require(actor, read(target));
            authorization.require(actor, read(adopted.target()));
        }
    }

    private static AccessRequest edit(Target target) {
        return new AccessRequest(target.scope(), read(target).resource(), ARTICLE_EDIT, "article-ai-adoption");
    }

    private static CommandScope scope(Target target) {
        return new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
    }

    private static List<String> fields(Apply input) {
        return List.of(CanonicalJson.digest(input));
    }
}
