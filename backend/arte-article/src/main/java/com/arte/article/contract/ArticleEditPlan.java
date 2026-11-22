package com.arte.article.contract;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.arte.article.contract.ArticleAi.Base;
import com.arte.article.contract.ArticleAi.Range;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Target;

import java.util.List;
import java.util.Objects;

/**
 * 用户确认的固定基准及有序正文修改。
 *
 * @param target 本次操作的目标文章或资源
 * @param base 发起操作时固定的修订或草稿基准
 * @param baseDigest 编辑基准的正文摘要
 * @param schemaVersion 正文或协议采用的结构版本
 * @param editorInstance 编辑器实例标识
 * @param operations 本次计划中按顺序执行的修改
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
public record ArticleEditPlan(Target target, Base base, String baseDigest, String schemaVersion,
                              @JsonProperty(required = false) String editorInstance, List<Edit> operations) {

    public static final String RECEIPT = "article:edit-plan:v1";
    public static final String COMMAND = "article:edit-plan:apply";

    public ArticleEditPlan {
        Objects.requireNonNull(target);
        Objects.requireNonNull(base);
        if (baseDigest == null || !baseDigest.matches("[a-f0-9]{64}") || !ArticleContracts.supportsDocumentSchema(schemaVersion)
                || (base.draftId() != null && (editorInstance == null || editorInstance.isBlank() || editorInstance.length() > 256))) {
            throw new IllegalArgumentException("Invalid edit plan base");
        }
        operations = List.copyOf(operations);
        if (operations.isEmpty() || operations.size() > 16 || operations.stream().map(Edit::id).distinct().count() != operations.size()) {
            throw new IllegalArgumentException("Invalid edit plan operations");
        }
    }

    /**
     * 对正文节点或选区可应用的修改方式。
     */
    public enum Operation {
        // 在目标节点前插入内容
        INSERT_BEFORE,
        // 在目标节点后插入内容
        INSERT_AFTER,
        // 在指定章节末尾插入内容
        APPEND_SECTION,
        // 替换指定正文节点
        REPLACE_NODE,
        // 删除指定正文节点
        DELETE_NODE,
        // 替换一个正文节点中的固定选区
        REPLACE_RANGE,
        // 调整标题级别
        HEADING_LEVEL
    }

    /**
     * 修改提案中提供内容的格式。
     */
    public enum Format {
        // 按纯文本解析
        TEXT,
        // 按 Markdown 解析
        MARKDOWN,
        // 使用结构化的 Tiptap 正文
        TIPTAP
    }

    /**
     * 编辑计划中的一项修改。
     *
     * @param id             当前记录的标识
     * @param operation      本次请求执行的操作
     * @param nodeId         正文中稳定的节点标识
     * @param range          正文节点中的选区
     * @param expectedDigest 调用方预期的内容摘要
     * @param format         输入、输出或导出的格式
     * @param fragment       待处理的正文片段
     * @param headingLevel   标题级别
     */
    public record Edit(String id, Operation operation, String nodeId, @JsonProperty(required = false) Range range,
                       String expectedDigest, @JsonProperty(required = false) Format format,
                       @JsonProperty(required = false) String fragment, @JsonProperty(required = false) Integer headingLevel) {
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

    /**
     * 应用编辑计划前展示的正文变化。
     *
     * @param confirmationDigest 用户确认的预览内容摘要
     * @param candidateDigest    预览候选正文的摘要
     * @param affectedNodes      修改涉及的正文节点标识
     * @param candidate          本次选出的候选内容或回答标识
     */
    public record Preview(String confirmationDigest, String candidateDigest, List<String> affectedNodes,
                          DocumentInput candidate) {
    }

    /**
     * 编辑计划提交后的正式修订。
     *
     * @param target 本次操作的目标文章或资源
     * @param articleVersion 文章资源版本
     * @param revisionNo 文章正文修订号
     * @param draftId 私有草稿标识
     * @param draftRevision 私有草稿修订号
     * @param contentDigest 规范化内容的摘要
     */
    public record Applied(Target target, long articleVersion, long revisionNo, String draftId, Long draftRevision,
                          String contentDigest) {
    }
}
