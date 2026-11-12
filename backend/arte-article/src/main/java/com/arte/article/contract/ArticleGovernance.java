package com.arte.article.contract;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 文章知识治理的固定版本、命令和可见视图。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
public final class ArticleGovernance {

    public static final String CHANGE_SCHEMA = "article:governance-change:v1";

    private ArticleGovernance() {
    }

    public record Changed(String id, long version) {
    }

    public record Fixed(Target target, long revisionNo, String nodeId) {
        public Fixed {
            Objects.requireNonNull(target);
            ArticleContracts.version(revisionNo);
            if (revisionNo < 1) {
                throw new IllegalArgumentException("Revision required");
            }
            if (nodeId != null) {
                ArticleContracts.resourceId(nodeId);
            }
        }
    }

    public record Template(String id, Fixed source, String name, boolean active, long version) {
    }

    public record CreateTemplate(Fixed source, String name) {
    }

    public record UseTemplate(Scope scope, String id, long version, String title) {
    }

    public record DisableTemplate(Scope scope, String id, long version) {
    }

    public record Link(String id, Fixed article, Fixed source, Instant createdAt) {
    }

    public record CreateLink(Fixed article, Fixed source) {
    }

    public enum LinkState {CURRENT, SOURCE_UPDATED, ANCHOR_UNAVAILABLE, UNAVAILABLE}

    public record LinkView(String id, Fixed article, Fixed source, String otherTitle, LinkState state) {
    }

    public record Links(List<LinkView> outgoing, List<LinkView> incoming) {
    }

    public enum ReviewState {REQUESTED, CHANGES_REQUESTED, APPROVED, CANCELLED}

    public enum ReviewAction {COMMENT, REQUEST_CHANGES, APPROVE, CANCEL, REASSIGN}

    public record Review(String id, Fixed fixed, String requester, String reviewer, String instruction,
                         ReviewState state, long version, Instant updatedAt) {
    }

    public record ReviewNote(String id, String author, String body, Instant createdAt) {
    }

    public record ReviewView(Review review, boolean currentRevision, boolean reviewerAvailable,
                             List<ReviewNote> notes) {
    }

    public record RequestReview(Fixed fixed, String reviewer, String instruction) {
    }

    public record UpdateReview(Target target, String id, long version, ReviewAction action, String reviewer,
                               String note) {
    }

    public enum MaintenanceState {UNVERIFIED, VERIFIED, NEEDS_UPDATE, EXPIRED}

    public record Maintenance(Target target, String owner, String applicability, Long verifiedRevision,
                              Instant verifiedAt, Instant dueAt, long version) {
    }

    public record MaintenanceView(Maintenance plan, MaintenanceState state, boolean sourceChanged) {
    }

    public record ChangeMaintenance(Target target, long version, String owner, String applicability, Instant dueAt,
                                    Long verifyRevision) {
    }

    public enum NoticeKind {REVIEW_REQUEST, REVIEW_UPDATE, REVIEW_REASSIGNED, MAINTENANCE_DUE, SOURCE_CHANGED, MENTION, COMMENT_REPLY, ACCESS_REQUEST}

    public record Notice(String id, Scope scope, String recipient, String articleId, NoticeKind kind,
                         String referenceId, Instant createdAt, Instant readAt) {
    }

    public record NoticeView(String id, Target target, String title, NoticeKind kind, String referenceId,
                             Instant createdAt, Instant readAt) {
    }

    public record MarkRead(Scope scope, String id) {
    }

    public record Profile(boolean enabled, String tone, String language, String length, String terminology,
                          String preserve, boolean muted) {
    }

    public record WorkspaceTerms(boolean enabled, String terminology, String preserve, String sensitivityNotice,
                                 boolean requireApprovedPublicRevision) {
    }

    public record WritingSettings(long personalVersion, Profile personal, long termsVersion, WorkspaceTerms terms,
                                  boolean canManageTerms) {
    }

    public record ChangeProfile(Scope scope, long version, Profile profile) {
    }

    public record ChangeTerms(Scope scope, long version, WorkspaceTerms terms) {
    }

    public record AccessApplication(Scope scope, String articleId) {
    }
}
