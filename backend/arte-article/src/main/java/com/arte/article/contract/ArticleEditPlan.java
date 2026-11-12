package com.arte.article.contract;

import com.arte.article.contract.ArticleAi.Base;
import com.arte.article.contract.ArticleAi.Range;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Target;

import java.util.List;
import java.util.Objects;

/**
 * 用户确认的固定基准及有序正文修改。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
public record ArticleEditPlan(Target target, Base base, String baseDigest, String schemaVersion,
                              String editorInstance, List<Edit> operations) {

    public static final String RECEIPT = "article:edit-plan:v1";
    public static final String COMMAND = "article:edit-plan:apply";

    public ArticleEditPlan {
        Objects.requireNonNull(target);
        Objects.requireNonNull(base);
        if (baseDigest == null || !baseDigest.matches("[a-f0-9]{64}") || !ArticleContracts.SCHEMA_VERSION.equals(schemaVersion)
                || (base.draftId() != null && (editorInstance == null || editorInstance.isBlank() || editorInstance.length() > 256))) {
            throw new IllegalArgumentException("Invalid edit plan base");
        }
        operations = List.copyOf(operations);
        if (operations.isEmpty() || operations.size() > 16 || operations.stream().map(Edit::id).distinct().count() != operations.size()) {
            throw new IllegalArgumentException("Invalid edit plan operations");
        }
    }

    public enum Operation {INSERT_BEFORE, INSERT_AFTER, APPEND_SECTION, REPLACE_NODE, DELETE_NODE, REPLACE_RANGE, HEADING_LEVEL}

    public enum Format {TEXT, MARKDOWN, TIPTAP}

    public record Edit(String id, Operation operation, String nodeId, Range range, String expectedDigest,
                       Format format, String fragment, Integer headingLevel) {
        public Edit {
            ArticleContracts.resourceId(id);
            ArticleContracts.resourceId(nodeId);
            Objects.requireNonNull(operation);
            boolean hasFragment = operation != Operation.DELETE_NODE && operation != Operation.HEADING_LEVEL;
            if (expectedDigest == null || !expectedDigest.matches("[a-f0-9]{64}")
                    || (operation == Operation.REPLACE_RANGE) != (range != null)
                    || range != null && !nodeId.equals(range.nodeId())
                    || hasFragment != (fragment != null && format != null)
                    || fragment != null && (fragment.isBlank() || fragment.length() > 32_000)
                    || operation == Operation.REPLACE_RANGE && format != Format.TEXT
                    || (operation == Operation.HEADING_LEVEL) != (headingLevel != null)
                    || headingLevel != null && (headingLevel < 1 || headingLevel > 6)) {
                throw new IllegalArgumentException("Invalid edit operation");
            }
        }
    }

    public record Preview(String confirmationDigest, String candidateDigest, List<String> affectedNodes,
                          DocumentInput candidate) {
    }

    public record Applied(Target target, long articleVersion, long revisionNo, String draftId, Long draftRevision,
                          String contentDigest) {
    }
}
