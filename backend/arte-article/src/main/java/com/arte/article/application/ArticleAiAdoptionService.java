package com.arte.article.application;

import com.arte.ai.api.entry.ChatResultEvidenceService;
import com.arte.ai.api.entry.PreparedActionService.Status;
import com.arte.ai.application.entry.ChatCommandService;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.article.contract.ArticleAi.*;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleAiService.Proposal;
import static com.arte.article.application.ArticleAiService.sameActor;
import static com.arte.article.contract.ArticleErrorCode.*;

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

        Mono<ArticleChatProposal.HistoryCopy> chatHistoryCopy(TrustedActor actor, ArticleChatProposal.HistoryQuery input);

        Mono<ArticleChatProposal.Availability> chatAvailability(TrustedActor actor, Target target, ChatResultEvidenceService.Evidence evidence);

        Mono<ArticleChatProposal.Preview> previewChat(TrustedActor actor, ArticleChatProposal.Prepare input, ChatResultEvidenceService.Evidence evidence);

        Mono<CommandReceipt<Adopted>> applyAdoption(TrustedActor actor, Authentication authentication, Apply input, CommandMeta meta,
                                                    ArticleAiService.Evidence evidence);

        Mono<CommandReceipt<Adopted>> undoAdoption(TrustedActor actor, Authentication authentication, Undo input, CommandMeta meta);

        default Mono<CommandReceipt<Adopted>> applyChatAdoption(TrustedActor actor, Authentication authentication, ArticleChatProposal.Confirm input,
                                                                CommandMeta meta, ArticleChatProposal.Fixed fixed, ChatResultEvidenceService.Evidence evidence,
                                                                Supplier<Mono<Void>> verifyEvidence) {
            return applyChatAdoption(actor, authentication, input, meta, fixed, evidence, verifyEvidence, null);
        }

        Mono<CommandReceipt<Adopted>> applyChatAdoption(TrustedActor actor, Authentication authentication, ArticleChatProposal.Confirm input,
                                                       CommandMeta meta, ArticleChatProposal.Fixed fixed, ChatResultEvidenceService.Evidence evidence,
                                                        Supplier<Mono<Void>> verifyEvidence,
                                                        Function<ArticleChatProposal.HistoryCopy, Mono<String>> createConversation);

        Mono<Optional<SectionSummary>> section(TrustedActor actor, Target target, Base base, String heading);

        Mono<CommandReceipt<SectionSummary>> saveSection(TrustedActor actor, SaveSection input, CommandMeta meta);
    }

    public ArticleAiAdoptionService publicChat(ChatResultEvidenceService chatResults, Clock clock) {
        this.chatResults = java.util.Objects.requireNonNull(chatResults);
        this.proposalClock = java.util.Objects.requireNonNull(clock);
        return this;
    }

    private final ArticleAiService ai;

    public ArticleAiAdoptionService(ArticleAiService ai, ReactiveAdoptions adoptions) {
        this.ai = ai;
        this.reactiveAdoptions = java.util.Objects.requireNonNull(adoptions);
    }

    public Mono<CommandReceipt<Adopted>> adopt(TrustedActor actor, Authentication auth, Apply input, CommandMeta meta) {
        return lookupReceipt(actor, input.target(), COMMAND, meta.operationKey()).flatMap(previous -> {
            if (!previous.requestDigest().equals(DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(input))))) {
                return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
            }
            return Mono.just(typedReceipt(previous));
        }).switchIfEmpty(Mono.defer(() -> ai.evidence(actor, auth, input.target(), input.invocationId())
                .flatMap(evidence -> reactiveAdoptions.applyAdoption(actor, auth, input, meta, evidence))));
    }

    public Mono<CommandReceipt<Adopted>> undo(TrustedActor actor, Authentication authentication, Undo input) {
        String key = ContentDigests.key("article-ai-undo", input.adoptionKey());
        var meta = new CommandMeta(key, java.util.UUID.randomUUID().toString());
        return reactiveAdoptions.undoAdoption(actor, authentication, input, meta);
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
                .map(ArticleAiAdoptionService::typedReceipt)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    public Mono<ArticleChatProposal.Availability> chatAvailability(TrustedActor actor, Authentication auth, ArticleChatProposal.Locate locate) {
        return chatEvidence(actor, auth, locate).flatMap(checked -> reactiveAdoptions.chatAvailability(actor, locate.target(), checked.evidence()))
                .map(available -> locate.sourceArticle() == null ? available : new ArticleChatProposal.Availability(
                        available.actions().stream().filter(action -> action != ArticleChatProposal.Action.NEW_ARTICLE).toList(), available.reason()));
    }

    public Mono<ArticleChatProposal.Preview> prepareChat(TrustedActor actor, Authentication auth, ArticleChatProposal.Prepare input) {
        var target = input.locate().target();
        return chatEvidence(actor, auth, input.locate())
                .flatMap(checked -> reactiveAdoptions.previewChat(actor, input, checked.evidence()).flatMap(preview -> {
                    if (input.locate().sourceArticle() == null)
                        return saveChatProposal(actor, target, preview).thenReturn(preview);
                    return ai.captureChatHistory(input.locate(), checked.evidence(), chatResults, checked.context()).flatMap(history -> {
                        var fixed = preview.fixed();
                        var withHistory = new ArticleChatProposal.Fixed(fixed.selection(), fixed.result(), fixed.targetDigest(), fixed.expiresAt(), history);
                        var stored = new ArticleChatProposal.Preview(preview.proposalId(), withHistory, preview.suggestedText(), preview.originalText());
                        return saveChatProposal(actor, target, stored).thenReturn(preview);
                    });
                }));
    }

    public Mono<ArticleChatProposal.HistoryPage> copiedHistory(TrustedActor actor, Authentication auth, ArticleChatProposal.HistoryQuery query) {
        return reactiveAdoptions.chatHistoryCopy(actor, query)
                .flatMap(copy -> ai.readChatHistory(actor, auth, copy, query))
                .defaultIfEmpty(new ArticleChatProposal.HistoryPage(null, null, List.of(), null, null));
    }

    public static ArticleChatProposal.Preview buildChatPreview(ArticleChatProposal.Prepare input, ChatResultEvidenceService.Evidence evidence,
                                                               String canonical, String existingSummary, String id, Instant expires) {
        String original = existingSummary;
        if (input.range() != null) {
            var range = input.range();
            original = ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to());
            if (original == null || !ArticleAiDocument.supportsRange(canonical, range.nodeId())) throw new ArticleFailure(STALE_ANCHOR);
        } else if (input.insertion() != null) {
            original = ArticleAiDocument.chatInsertionContext(canonical, input.insertion());
        }
        var fixed = new ArticleChatProposal.Fixed(input, evidence.result(),
                canonical == null ? null : ContentDigests.sha256(canonical), expires);
        return new ArticleChatProposal.Preview(id, fixed, evidence.text(), original);
    }

    public Mono<CommandReceipt<Adopted>> adoptChat(TrustedActor actor, Authentication auth, ArticleChatProposal.Confirm input, CommandMeta meta) {
        return adoptChat(actor, auth, input, meta, null);
    }

    public Mono<CommandReceipt<Adopted>> adoptChat(TrustedActor actor, Authentication auth, ArticleChatProposal.Confirm input, CommandMeta meta,
                                                   ChatCommandService commands) {
        requireChatEnabled();
        var target = input.target();
        var fields = List.of(CanonicalJson.digest(input));
        return lookupReceipt(actor, target, CHAT_COMMAND, meta.operationKey())
                .flatMap(previous -> {
                    if (!previous.requestDigest().equals(DefaultCommandExecutor.digest(fields)))
                        return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
                    return Mono.just(typedReceipt(previous));
                }).switchIfEmpty(Mono.defer(() -> lookupChatProposal(actor, input)
                        .flatMap(fixed -> chatEvidence(actor, auth, fixed.selection().locate()).flatMap(checked -> {
                            Function<Function<ArticleChatProposal.HistoryCopy, Mono<String>>, Mono<CommandReceipt<Adopted>>> apply =
                                    create -> reactiveAdoptions.applyChatAdoption(actor, auth, input, meta, fixed, checked.evidence(),
                                            () -> chatResults.requireForReactiveAdoption(checked.evidence(), checked.context()), create);
                            if (fixed.selection().locate().sourceArticle() == null) return apply.apply(null);
                            if (commands == null || fixed.historyCopy() == null)
                                return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
                            return ai.withChatCopyCreator(actor, auth, target, meta.operationKey(), commands, apply);
                        }))));
    }

    public Mono<CommandReceipt<Adopted>> chatReceipt(TrustedActor actor, Target target, String key) {
        requireChatEnabled();
        return lookupReceipt(actor, target, CHAT_COMMAND, key)
                .map(ArticleAiAdoptionService::typedReceipt)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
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
        var material = choice.insertion() != null ? Material.INSERTION : choice.range() != null ? Material.RANGE : Material.NONE;
        var selection = new Selection(material, choice.base(), choice.range(), false, false, null, choice.insertion());
        return new Proposal(evidence.query().candidate().executionId(), evidence.executionVersion(), evidence.result().contentDigest(),
                evidence.text(), null, selection, task, evidence.sources(), evidence.truncations(), null);
    }

    public static Apply chatAdoptionInput(ArticleChatProposal.Confirm input, ArticleChatProposal.Prepare choice, Proposal proposal) {
        var destination = choice.action() == ArticleChatProposal.Action.NEW_ARTICLE ? Destination.NEW_ARTICLE : Destination.EDITOR;
        return new Apply(input.target(), proposal.invocationId(), proposal.resultDigest(), destination, input.edited(), input.title(),
                input.editorInstance(), null, null);
    }

    public static Adopted chatAdoptionResult(Apply apply, Proposal proposal, Applied written, String text, String documentDigest,
                                             String copiedConversationId) {
        return new Adopted(proposal.invocationId(), proposal.resultVersion(), proposal.resultDigest(), ContentDigests.sha256(text), documentDigest,
                apply.edited() != null, apply.destination(), apply.target(), written.target(), written.articleVersion(), written.revision(), written.draftId(),
                written.draftRevision(), proposal.sources(), "COPY_APPROVED", null, copiedConversationId);
    }

    private record ChatEvidence(ChatResultEvidenceService.Evidence evidence,
                                com.arte.ai.common.execution.ExecutionContext context) {
    }

    private Mono<ChatEvidence> chatEvidence(TrustedActor actor, Authentication auth, ArticleChatProposal.Locate locate) {
        requireChatEnabled();
        var linked = reactiveAdoptions.requireLinked(actor, locate);
        return linked.then(Mono.defer(() -> ai.readContext(auth, locate.target(), true, current -> {
            sameActor(actor, current);
            return chatResults.find(locate.candidate(), current).map(evidence -> new ChatEvidence(evidence, current));
        })));
    }

    private void requireChatEnabled() {
        if (chatResults == null) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    private Mono<Void> saveChatProposal(TrustedActor actor, Target target, ArticleChatProposal.Preview preview) {
        return reactiveAdoptions.saveChatProposal(actor, target, preview.proposalId(), preview.fixed());
    }

    private Mono<ArticleChatProposal.Fixed> lookupChatProposal(TrustedActor actor, ArticleChatProposal.Confirm input) {
        return reactiveAdoptions.chatProposal(actor, input);
    }

    public static ArticleChatProposal.Availability availableChatActions(boolean edit, boolean create) {
        var actions = new ArrayList<ArticleChatProposal.Action>();
        if (edit) {
            actions.add(ArticleChatProposal.Action.APPEND);
            actions.add(ArticleChatProposal.Action.INSERT_AT_CURSOR);
            actions.add(ArticleChatProposal.Action.REPLACE);
            actions.add(ArticleChatProposal.Action.SUMMARY);
        }
        if (create) actions.add(ArticleChatProposal.Action.NEW_ARTICLE);
        return new ArticleChatProposal.Availability(List.copyOf(actions), actions.isEmpty() ? ACCESS_DENIED.name() : null);
    }

    public static boolean hasCurrentArticleAndOnlyFormalSources(Target target, ChatResultEvidenceService.Evidence evidence) {
        return evidence.sources().stream().anyMatch(source -> target.articleId().equals(source.resource().resourceId()))
                && evidence.sources().stream().allMatch(source -> {
            var ref = source.resource();
            if (!"article".equals(ref.resourceType()) || ref.draftId() != null
                    || ArticleAiContextAdapter.collectionQualifier(ref.rangeRef()) != null) return false;
            var sourceScope = ArticleAiContextAdapter.searchScope(ref);
            return sourceScope == null || target.scope().equals(sourceScope);
        });
    }

    public Mono<Optional<SectionSummary>> section(TrustedActor actor, Target target, Base base, String heading) {
        ArticleContracts.resourceId(heading);
        return reactiveAdoptions.section(actor, target, base, heading);
    }

    public Mono<CommandReceipt<SectionSummary>> saveSection(TrustedActor actor, SaveSection input, CommandMeta meta) {
        return reactiveAdoptions.saveSection(actor, input, meta);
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
     * @param contentDigest  保存回执已提供的正式修订正文摘要，可以为空
     */
    public record Applied(Target target, long articleVersion, long revision, String draftId, Long draftRevision, String contentDigest) {
        public Applied(Target target, long articleVersion, long revision, String draftId, Long draftRevision) {
            this(target, articleVersion, revision, draftId, draftRevision, null);
        }
    }

    public static DocumentInput adoptionDocument(Apply input, ArticleAiService.Proposal proposal, String canonical, String text) {
        Range range = proposal.task() != null && proposal.task().editsRange() ? proposal.selection().range() : null;
        return input.translationPlacement() != null
                ? ArticleAiDocument.translate(canonical, range, input.translationPlacement(), text)
                : proposal.task() == null && proposal.selection().insertion() != null
                ? ArticleAiDocument.insertChatText(canonical, proposal.selection().insertion(), text)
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

    public static String editorInstance(Apply input) {
        if (input.editorInstance() == null) {
            throw new IllegalArgumentException("Editor instance required for draft");
        }
        return input.editorInstance();
    }

    private Mono<StoredCommandReceipt> lookupReceipt(TrustedActor actor, Target target, String command, String key) {
        return reactiveAdoptions.adoptionReceipt(actor, target, command, key);
    }

    @SuppressWarnings("unchecked")
    private static CommandReceipt<Adopted> typedReceipt(StoredCommandReceipt stored) {
        if (!SCHEMA.equals(stored.resultSchema()) || !(stored.receipt().value() instanceof Adopted)) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
        return (CommandReceipt<Adopted>) stored.receipt();
    }

}
