package com.arte.article.contract;

import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.generation.GenerationOptions;
import com.arte.core.pojo.reference.DefinitionRef;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.arte.article.contract.ArticleWriting.Target;

/**
 * 文章 AI 会话、场景、提案和采纳契约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public final class ArticleAi {

    private ArticleAi() {
    }

    public enum Material {NONE, FULL, RANGE, CHAPTER}

    public enum Task {
        POLISH("polish"), PROOFREAD("proofread"), TRANSLATE("translate"), REWRITE("rewrite"),
        CONTINUE("continue"), SUMMARIZE("summarize"), TITLE("title"), EXPAND("expand"), CONDENSE("condense"),
        OUTLINE("outline"), EXPLAIN("explain"), COMPARE("compare"), REVIEW("review"), SECTION_SUMMARY("section-summary"),
        FORMULA_SUGGESTION("formula-suggestion"), DIAGRAM_SUGGESTION("diagram-suggestion");

        private final DefinitionRef action;

        Task(String id) {
            action = new DefinitionRef("action", id, "1");
        }

        public DefinitionRef action() {
            return action;
        }

        public boolean editsRange() {
            return switch (this) {
                case POLISH, PROOFREAD, TRANSLATE, REWRITE, CONTINUE, EXPAND, CONDENSE -> true;
                default -> false;
            };
        }
    }

    public enum Destination {EDITOR, PRIVATE_DRAFT, FORMAL, NEW_ARTICLE, EXISTING_ARTICLE}

    public record Range(String nodeId, int from, int to) {
        public Range {
            ArticleContracts.resourceId(nodeId);
            if (from < 0 || to <= from) {
                throw new IllegalArgumentException("Invalid range");
            }
        }
    }

    public record Base(long articleVersion, long revisionNo, String draftId, Long draftRevision) {
        public Base {
            ArticleContracts.version(articleVersion);
            ArticleContracts.version(revisionNo);
            if ((draftId == null) != (draftRevision == null)) {
                throw new IllegalArgumentException("Invalid draft base");
            }
            if (draftId != null) {
                ArticleContracts.resourceId(draftId);
                ArticleContracts.version(draftRevision);
            }
        }
    }

    public record Selection(Material material, Base base, Range range, boolean before, boolean after,
                            String headingId) {
        public Selection {
            Objects.requireNonNull(material);
            if (material != Material.NONE && base == null || (material == Material.RANGE) != (range != null)
                    || material != Material.RANGE && (before || after) || (material == Material.CHAPTER) != (headingId != null)) {
                throw new IllegalArgumentException("Invalid material selection");
            }
            if (headingId != null) {
                ArticleContracts.resourceId(headingId);
            }
        }
    }

    public record Reference(String articleId, long revisionNo) {
        public Reference {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(revisionNo);
        }
    }

    public record CollectionInput(String collectionId, long membershipVersion) {
        public CollectionInput {
            ArticleContracts.resourceId(collectionId);
            ArticleContracts.version(membershipVersion);
        }
    }

    public record Submit(Target target, String conversationId, Long expectedVersion, Task task, String text,
                         Selection selection, List<Reference> references, DefinitionRef capability,
                         DefinitionRef binding, String budgetRef,
                         long maxInputTokens, GenerationOptions generation, long timeoutSeconds,
                         @JsonInclude(JsonInclude.Include.NON_NULL) CollectionInput collection,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean usePreferences) {
        public Submit(Target target, String conversationId, Long expectedVersion, Task task, String text,
                      Selection selection, List<Reference> references, DefinitionRef capability, DefinitionRef binding,
                      String budgetRef, long maxInputTokens, GenerationOptions generation, long timeoutSeconds) {
            this(target, conversationId, expectedVersion, task, text, selection, references, capability, binding,
                    budgetRef, maxInputTokens, generation, timeoutSeconds, null, null);
        }

        public Submit(Target target, String conversationId, Long expectedVersion, Task task, String text,
                      Selection selection, List<Reference> references, DefinitionRef capability, DefinitionRef binding,
                      String budgetRef, long maxInputTokens, GenerationOptions generation, long timeoutSeconds, CollectionInput collection) {
            this(target, conversationId, expectedVersion, task, text, selection, references, capability, binding,
                    budgetRef, maxInputTokens, generation, timeoutSeconds, collection, null);
        }

        public Submit {
            Objects.requireNonNull(target);
            Objects.requireNonNull(selection);
            references = references == null ? List.of() : ContractChecks.list(references, "references", 0, 4);
            ContractChecks.unique(references, "references");
            ContractChecks.optionalId(conversationId, "conversationId");
            if ((task == null) == (conversationId == null) || (conversationId == null) != (expectedVersion == null)
                    || collection != null && (task != null || selection.material() != Material.NONE || !references.isEmpty())
                    || task != null && selection.material() == Material.NONE
                    || task != null && task.editsRange() && selection.material() != Material.RANGE
                    || task == Task.COMPARE && references.isEmpty()
                    || task == Task.SECTION_SUMMARY && (selection.material() != Material.CHAPTER || selection.base().draftId() != null)) {
                throw new IllegalArgumentException("Invalid article AI task");
            }
            if (expectedVersion != null) {
                ContractChecks.range(expectedVersion, "expectedVersion", 0, Long.MAX_VALUE - 1);
            }
            text = text == null ? "" : text.strip();
            if (text.length() > (task == null ? 64000 : 4096) || task == null && text.isEmpty()) {
                throw new IllegalArgumentException("Invalid instruction");
            }
            Objects.requireNonNull(capability).requireType("capability");
            Objects.requireNonNull(binding).requireType("binding");
            ContractChecks.id(budgetRef, "budgetRef");
            ContractChecks.range(maxInputTokens, "maxInputTokens", 1, 10_000_000);
            Objects.requireNonNull(generation);
            ContractChecks.range(timeoutSeconds, "timeoutSeconds", 1, 3600);
        }
    }

    public record CreateConversation(Target target, DefinitionRef chatProfile) {
        public CreateConversation {
            Objects.requireNonNull(target);
            if (chatProfile != null) {
                chatProfile.requireType("chat-profile");
            }
        }
    }

    public record ConversationLink(String conversationId, Target target, String title, DefinitionRef chatProfile) {
    }

    public record Operation(String key, String invocationId, Instant acceptedAt, String conversationId, Task task,
                            Selection selection) {
    }

    public record Apply(Target target, String invocationId, String resultDigest, Destination destination,
                        String edited, String title, String editorInstance, Target existing, Base existingBase) {
        public Apply {
            Objects.requireNonNull(target);
            Objects.requireNonNull(destination);
            ContractChecks.id(invocationId, "invocationId");
            ContractChecks.digest(resultDigest, "resultDigest");
            if (edited != null) {
                ContractChecks.text(edited, "edited", 128_000);
            }
            if (title != null) {
                ContractChecks.text(title, "title", 500);
            }
            ContractChecks.optionalId(editorInstance, "editorInstance");
            boolean useExisting = destination == Destination.EXISTING_ARTICLE;
            if (useExisting && (existing == null || existingBase == null || existingBase.draftId() != null
                    || existing.equals(target) || !existing.scope().equals(target.scope())) || !useExisting && (existing != null || existingBase != null)) {
                throw new IllegalArgumentException("Invalid adoption destination");
            }
        }
    }

    public record SectionSummary(String headingId, long revisionNo, String sectionDigest, String summary,
                                 boolean stale) {
    }

    public record SaveSection(Target target, Base base, String headingId, String summary) {
        public SaveSection {
            Objects.requireNonNull(target);
            if (base == null || base.draftId() != null) {
                throw new IllegalArgumentException("Section summary requires a formal revision");
            }
            ArticleContracts.resourceId(headingId);
            ContractChecks.text(summary, "summary", 4000);
        }
    }

    public record Adopted(String invocationId, long resultVersion, String resultDigest, String fragmentDigest,
                          String appliedDocumentDigest,
                          boolean edited, Destination destination, Target originalTarget, Target target,
                          Long articleVersion,
                          Long revisionNo, String draftId, Long draftRevision, List<SourceRef> sources,
                          String policy) {
    }
}
