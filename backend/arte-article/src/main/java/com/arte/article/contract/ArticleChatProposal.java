package com.arte.article.contract;

import com.arte.ainew.api.entry.ChatResultEvidenceService;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.ResultRef;
import com.arte.article.contract.ArticleAi.Base;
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

    public record Locate(Target target, ChatResultEvidenceService.Query candidate) {
        public Locate {
            Objects.requireNonNull(target);
            Objects.requireNonNull(candidate);
        }
    }

    public enum Action {APPEND, REPLACE, SUMMARY, NEW_ARTICLE}

    public record Availability(List<Action> actions, String reason) {
    }

    public record Prepare(Locate locate, Action action, Base base, Range range) {
        public Prepare {
            Objects.requireNonNull(locate);
            Objects.requireNonNull(action);
            if ((action == Action.NEW_ARTICLE) != (base == null) || (action == Action.REPLACE) != (range != null)
                    || action == Action.SUMMARY && base.draftId() != null) {
                throw new IllegalArgumentException("Invalid chat proposal target");
            }
        }
    }

    public record Fixed(Prepare selection, ResultRef result, String targetDigest, Instant expiresAt) {
    }

    public record Preview(String proposalId, Fixed fixed, String suggestedText, String originalText) {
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
