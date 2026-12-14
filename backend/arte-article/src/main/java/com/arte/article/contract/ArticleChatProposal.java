package com.arte.article.contract;

import com.arte.ai.api.entry.ChatResultEvidenceService;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.execution.ResultRef;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.article.contract.ArticleAi.Base;
import com.arte.article.contract.ArticleAi.Insertion;
import com.arte.article.contract.ArticleAi.Range;
import com.arte.article.contract.ArticleWriting.Target;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Public chat has no implicit article edit target.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public final class ArticleChatProposal {

    private ArticleChatProposal() {
    }

    public record Locate(Target target, ChatResultEvidenceService.Query candidate, Target sourceArticle) {
        public Locate(Target target, ChatResultEvidenceService.Query candidate) {
            this(target, candidate, null);
        }

        public Locate {
            Objects.requireNonNull(target);
            Objects.requireNonNull(candidate);
            if (sourceArticle != null && (target.equals(sourceArticle) || !target.scope().equals(sourceArticle.scope()))) {
                throw new IllegalArgumentException("Copy source must be another article in the same space");
            }
        }
    }

    public enum Action {APPEND, INSERT_AT_CURSOR, REPLACE, SUMMARY, NEW_ARTICLE}

    public record Availability(List<Action> actions, String reason) {
    }

    public record Prepare(Locate locate, Action action, Base base, Range range, Insertion insertion) {
        public Prepare(Locate locate, Action action, Base base, Range range) {
            this(locate, action, base, range, null);
        }

        public Prepare {
            Objects.requireNonNull(locate);
            Objects.requireNonNull(action);
            if ((action == Action.NEW_ARTICLE) != (base == null) || (action == Action.REPLACE) != (range != null)
                    || (action == Action.INSERT_AT_CURSOR) != (insertion != null)
                    || action == Action.NEW_ARTICLE && locate.sourceArticle() != null
                    || action == Action.SUMMARY && base.draftId() != null) {
                throw new IllegalArgumentException("Invalid chat proposal target");
            }
        }
    }

    public record Fixed(Prepare selection, ResultRef result, String targetDigest, Instant expiresAt,
                        HistoryCopy historyCopy) {
        public Fixed(Prepare selection, ResultRef result, String targetDigest, Instant expiresAt) {
            this(selection, result, targetDigest, expiresAt, null);
        }
    }

    public record Preview(String proposalId, Fixed fixed, String suggestedText, String originalText) {
    }

    /**
     * 复制只固定原消息和回答引用，实际阅读仍校验原会话和资料的当前权限。
     */
    public record HistoryCopy(Target sourceArticle, String conversationTitle, ChatResultEvidenceService.Query selected,
                              List<HistoryTurn> turns) {
        public HistoryCopy {
            turns = List.copyOf(turns);
        }
    }

    public record HistoryTurn(String turnId, long sequence, List<HistoryAnswer> answers, AnswerCandidate selected) {
        public HistoryTurn {
            answers = List.copyOf(answers);
        }
    }

    public record HistoryAnswer(AnswerCandidate candidate, String resultId) {
    }

    public record HistoryQuery(Target target, String conversationId, Integer offset) {
        public HistoryQuery {
            Objects.requireNonNull(target);
            ContractChecks.id(conversationId, "conversationId");
            if (offset != null && offset < 0) throw new IllegalArgumentException("Invalid history offset");
        }
    }

    public record HistoryMessage(HistoryTurn turn, ChatMessage question) {
    }

    public record HistoryPage(String sourceTitle, ChatResultEvidenceService.Query selected,
                              List<HistoryMessage> messages,
                              Integer previousOffset, Integer nextOffset) {
    }

    public record Confirm(Target target, String proposalId, String edited, String title, String editorInstance) {
        public Confirm {
            Objects.requireNonNull(target);
            ContractChecks.id(proposalId, "proposalId");
            if (edited != null) ContractChecks.text(edited, "edited", 128_000);
            if (title != null) ContractChecks.text(title, "title", 500);
            ContractChecks.optionalId(editorInstance, "editorInstance");
        }
    }
}
