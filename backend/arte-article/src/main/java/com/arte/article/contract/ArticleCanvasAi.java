package com.arte.article.contract;

import com.arte.ainew.pojo.budget.Money;
import com.arte.article.contract.ArticleCanvas.Branch;
import com.arte.article.contract.ArticleCanvas.Position;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 文章画布 AI 的固定目标、准备、线程及草稿采纳契约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
public final class ArticleCanvasAi {

    public static final String OPERATION_RESULT = "article:canvas-ai-operation:v1";
    public static final String ADOPTION_RESULT = "article:canvas-ai-adoption:v1";

    private ArticleCanvasAi() {
    }

    public record TargetRef(Scope scope, String articleId, Branch branch) {
        public TargetRef {
            new Target(scope, articleId);
            Objects.requireNonNull(branch);
        }

        public Target target() {
            return new Target(scope, articleId);
        }
    }

    public record DraftRef(String canvasDraftId, long canvasDraftVersion, String editorInstance, String sourceDigest,
                           Position targetNode) {
        public DraftRef {
            ArticleContracts.resourceId(canvasDraftId);
            ArticleContracts.version(canvasDraftVersion);
            ArticleContracts.resourceId(editorInstance);
            if (sourceDigest == null || !sourceDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid canvas draft digest");
            }
            Objects.requireNonNull(targetNode);
        }
    }

    public record Basis(String kind, String candidateId, String sourceDigest) {
    }

    public record Selection(String kind, String pageId, List<String> nodeIds, String rootNodeId) {
        public Selection {
            nodeIds = nodeIds == null ? List.of() : List.copyOf(nodeIds);
            if (nodeIds.size() > 200) {
                throw new IllegalArgumentException("too many canvas nodes");
            }
        }
    }

    public record History(String mode, String headTurnId, int maxTurns) {
    }

    public record Prepare(TargetRef target, DraftRef targetDraft, String canvasType, String task, String instruction,
                          Basis basis, Selection selection, String threadId, long expectedThreadVersion,
                          String parentTurnId,
                          History history, List<ResourceVersionRef> references, DefinitionRef capability,
                          DefinitionRef binding,
                          String budgetRef, long maxInputTokens, int maxOutputTokens, int timeoutSeconds) {
        public Prepare {
            Objects.requireNonNull(target);
            Objects.requireNonNull(targetDraft);
            if (!List.of("drawio", "mindmap").contains(canvasType) || !List.of("GENERATE", "PATCH").contains(task)
                    || instruction == null || instruction.isBlank() || instruction.length() > 4096
                    || maxInputTokens < 1 || maxInputTokens > 65536 || maxOutputTokens < 1 || maxOutputTokens > 32768
                    || timeoutSeconds < 1 || timeoutSeconds > 300 || budgetRef == null || budgetRef.isBlank()) {
                throw new IllegalArgumentException("invalid canvas AI prepare");
            }
            Objects.requireNonNull(basis);
            Objects.requireNonNull(selection);
            Objects.requireNonNull(history);
            references = references == null ? List.of() : List.copyOf(references);
            if (references.size() > 4 || history.maxTurns() < 0 || history.maxTurns() > 4
                    || !List.of("NONE", "ANCESTORS").contains(history.mode())) {
                throw new IllegalArgumentException("invalid canvas AI materials");
            }
            ArticleContracts.version(expectedThreadVersion);
            Objects.requireNonNull(capability).requireType("capability");
            Objects.requireNonNull(binding).requireType("binding");
        }
    }

    public record Submit(TargetRef target, String prepareId, String contentDigest, long expectedThreadVersion) {
        public Submit {
            Objects.requireNonNull(target);
            ArticleContracts.resourceId(prepareId);
            digest(contentDigest);
            ArticleContracts.version(expectedThreadVersion);
        }
    }

    public record Query(TargetRef target, String threadId, String operationKey, String candidateId,
                        String materialSnapshotId,
                        String cursor, Integer limit) {
        public Query {
            Objects.requireNonNull(target);
            for (String id : new String[]{threadId, operationKey, candidateId, materialSnapshotId}) {
                if (id != null) {
                    ArticleContracts.resourceId(id);
                }
            }
            if (cursor != null && cursor.length() > 256 || limit != null && (limit < 1 || limit > 50)) {
                throw new IllegalArgumentException("invalid canvas page");
            }
        }
    }

    public record Cancel(TargetRef target, String turnId, long expectedThreadVersion) {
        public Cancel {
            Objects.requireNonNull(target);
            ArticleContracts.resourceId(turnId);
            ArticleContracts.version(expectedThreadVersion);
        }
    }

    public record Adopt(TargetRef target, String candidateId, String resultDigest, String candidateSourceDigest,
                        String destination, DraftRef targetDraft, long expectedThreadVersion) {
        public Adopt {
            Objects.requireNonNull(target);
            Objects.requireNonNull(targetDraft);
            ArticleContracts.resourceId(candidateId);
            digest(resultDigest);
            digest(candidateSourceDigest);
            ArticleContracts.version(expectedThreadVersion);
            if (!List.of("APPLY_DRAFT", "NEW_DRAFT").contains(destination)) {
                throw new IllegalArgumentException("invalid canvas destination");
            }
        }
    }

    public record Undo(TargetRef target, String adoptionId, String editorInstance, long expectedDraftVersion,
                       String expectedSourceDigest) {
        public Undo {
            Objects.requireNonNull(target);
            ArticleContracts.resourceId(adoptionId);
            ArticleContracts.resourceId(editorInstance);
            ArticleContracts.version(expectedDraftVersion);
            digest(expectedSourceDigest);
        }
    }

    public record Options(TargetRef target, DraftRef targetDraft, String candidateId) {
        public Options {
            Objects.requireNonNull(target);
            Objects.requireNonNull(targetDraft);
            if (candidateId != null) {
                ArticleContracts.resourceId(candidateId);
            }
        }
    }

    public record AdoptionQuery(TargetRef target, String operationKey, String command) {
        public AdoptionQuery {
            Objects.requireNonNull(target);
            ArticleContracts.resourceId(operationKey);
            if (!List.of("adopt", "undo").contains(command)) {
                throw new IllegalArgumentException("invalid canvas command");
            }
        }
    }

    public record Reference(TargetRef target, String articleId, long revisionNo, String headingId) {
        public Reference {
            Objects.requireNonNull(target);
            ArticleContracts.resourceId(articleId);
            if (revisionNo < 1) {
                throw new IllegalArgumentException("invalid article revision");
            }
            if (headingId != null) {
                ArticleContracts.resourceId(headingId);
            }
        }
    }

    private static void digest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid canvas digest");
        }
    }

    public record Turn(String id, String threadId, String parentTurnId, String materialId, String operationKey,
                       String requestDigest,
                       String invocationId, String executionState, String candidateState, String candidateId,
                       JsonNode question,
                       String failureCode, long version, Instant createdAt, Validation validation) {
        public Turn(String id, String threadId, String parentTurnId, String materialId, String operationKey, String requestDigest,
                    String invocationId, String executionState, String candidateState, String candidateId, JsonNode question,
                    String failureCode, long version, Instant createdAt) {
            this(id, threadId, parentTurnId, materialId, operationKey, requestDigest, invocationId, executionState, candidateState,
                    candidateId, question, failureCode, version, createdAt, null);
        }
    }

    public record Validation(String stage, String path, String reason) {
    }

    public record Operation(TargetRef target, String threadId, long threadVersion, Turn turn) {
    }

    public record Adoption(String adoptionId, long threadVersion, String canvasDraftId, long canvasDraftVersion,
                           String sourceDigest, String source, String editorInstance, boolean undoAvailable) {
    }

    public record Prepared(String prepareId, Instant expiresAt, String contentDigest, String basisDigest,
                           String selectionDigest, String targetDraftDigest, String materialSnapshotId,
                           JsonNode materials,
                           List<String> historyTurns, List<String> truncations, DefinitionRef action,
                           DefinitionRef schemaRef,
                           long estimatedInputTokens, Money maximumFee) {
    }
}
