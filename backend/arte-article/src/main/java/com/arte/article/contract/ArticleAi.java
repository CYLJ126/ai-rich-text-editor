package com.arte.article.contract;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.arte.ai.api.entry.ActionConfigurations;
import com.arte.ai.api.entry.PreparedActionService;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.generation.GenerationOptions;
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

    /**
     * 用户选定的正文范围。
     */
    public enum Material {
        // 不附带正文
        NONE,
        // 使用整篇正文
        FULL,
        // 使用节点选区及可选的相邻文字
        RANGE,
        // 使用指定章节
        CHAPTER,
        INSERTION
    }

    /**
     * 翻译结果在原文中的应用位置。
     */
    public enum TranslationPlacement {
        REPLACE, APPEND_INLINE, INSERT_QUOTE
    }

    /**
     * 文章 AI 提供的写作任务。
     */
    public enum Task {
        // 润色选中文本
        POLISH("polish"),
        // 校对用词、拼写和标点
        PROOFREAD("proofread"),
        // 翻译选中的内容
        TRANSLATE("translate"),
        // 按指令改写选区
        REWRITE("rewrite"),
        // 续写选区后面的内容
        CONTINUE("continue"),
        // 概括正文要点
        SUMMARIZE("summarize"),
        // 拟写文章标题
        TITLE("title"),
        // 扩展正文内容
        EXPAND("expand"),
        // 压缩正文长度
        CONDENSE("condense"),
        // 提炼文章提纲
        OUTLINE("outline"),
        // 解释目标内容
        EXPLAIN("explain"),
        // 比较目标与参考资料
        COMPARE("compare"),
        // 检查文章内容并给出审阅建议
        REVIEW("review"),
        // 生成指定章节的摘要
        SECTION_SUMMARY("section-summary"),
        // 给出公式改写建议
        FORMULA_SUGGESTION("formula-suggestion"),
        // 给出图表表达建议
        DIAGRAM_SUGGESTION("diagram-suggestion"),
        WRITE_AT_CURSOR("write-at-cursor"),
        INLINE_COMPLETE("inline-complete"),
        QUESTION("question");

        private final DefinitionRef action;

        Task(String id) {
            action = new DefinitionRef("action", id, "1");
        }

        public DefinitionRef action() {
            return action;
        }

        public boolean supportsPreparation() {
            return editsRange() || insertsAtCursor() || this == TITLE || this == SUMMARIZE || this == SECTION_SUMMARY || this == OUTLINE;
        }

        public boolean insertsAtCursor() {
            return this == WRITE_AT_CURSOR || this == INLINE_COMPLETE;
        }

        public boolean editsRange() {
            return switch (this) {
                case POLISH, PROOFREAD, TRANSLATE, REWRITE, CONTINUE, EXPAND, CONDENSE -> true;
                default -> false;
            };
        }
    }

    /**
     * AI 提案确认后的保存位置。
     */
    public enum Destination {
        // 采纳到当前编辑目标
        EDITOR,
        // 保存到个人私有草稿
        PRIVATE_DRAFT,
        // 保存为新的正式修订
        FORMAL,
        // 以提案创建新文章
        NEW_ARTICLE,
        // 将提案保存到指定的已有文章
        EXISTING_ARTICLE
    }

    /**
     * 同一个正文节点中的选区。
     *
     * @param nodeId 正文中稳定的节点标识
     * @param from 区间起点
     * @param to 区间终点
     */
    public record Range(String nodeId, int from, int to) {
        public Range {
            ArticleContracts.resourceId(nodeId);
            if (from < 0 || to <= from) {
                throw new IllegalArgumentException("Invalid range");
            }
        }
    }

    /**
     * 发起 AI 操作时固定的正文或草稿基准。
     *
     * @param articleVersion 文章资源版本
     * @param revisionNo 文章正文修订号
     * @param draftId 私有草稿标识
     * @param draftRevision 私有草稿修订号
     */
    public record Base(long articleVersion, long revisionNo, @JsonProperty(required = false) String draftId,
                       @JsonProperty(required = false) Long draftRevision) {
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

    /**
     * 本次 AI 操作所选的正文范围和相邻内容。
     *
     * @param material 用户选中的正文范围
     * @param base 发起操作时固定的修订或草稿基准
     * @param range 正文节点中的选区
     * @param before 是否同时选入选区前面的正文
     * @param after 是否同时选入选区后面的正文
     * @param headingId 章节标题节点标识
     */
    public record Selection(Material material, Base base, Range range, boolean before, boolean after,
                            String headingId, @JsonInclude(JsonInclude.Include.NON_NULL) Insertion insertion) {
        public Selection(Material material, Base base, Range range, boolean before, boolean after, String headingId) {
            this(material, base, range, before, after, headingId, null);
        }

        public Selection {
            Objects.requireNonNull(material);
            if (material != Material.NONE && base == null || (material == Material.RANGE) != (range != null)
                    || material != Material.RANGE && material != Material.INSERTION && (before || after)
                    || (material == Material.INSERTION) != (insertion != null)
                    || (material == Material.CHAPTER) != (headingId != null)) {
                throw new IllegalArgumentException("Invalid material selection");
            }
            if (headingId != null) {
                ArticleContracts.resourceId(headingId);
            }
        }
    }

    public record Insertion(String nodeId, int offset) {
        public Insertion {
            ArticleContracts.resourceId(nodeId);
            if (offset < 0) throw new IllegalArgumentException("Invalid insertion offset");
        }
    }

    /**
     * 用作 AI 参考资料的固定文章修订。
     *
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     */
    public record Reference(String articleId, long revisionNo) {
        public Reference {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(revisionNo);
        }
    }

    /**
     * 作为 AI 资料来源的集合及其成员版本。
     *
     * @param collectionId 集合标识
     * @param membershipVersion 集合成员关系的版本
     */
    public record CollectionInput(String collectionId, long membershipVersion) {
        public CollectionInput {
            ArticleContracts.resourceId(collectionId);
            ArticleContracts.version(membershipVersion);
        }
    }

    /**
     * 发起文章 AI 写作任务或对话的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param conversationId AI 会话标识
     * @param expectedVersion 调用方预期的资源版本
     * @param task 本次执行的写作任务类型
     * @param text 正文、选区或模型输出的文本
     * @param selection 本次固定的文章、范围或资料选择
     * @param references 参与本次操作的固定资料引用
     * @param capability 本次调用使用的固定 AI 能力版本
     * @param binding 所选模型绑定的固定版本
     * @param budgetRef 本次调用使用的预算引用
     * @param maxInputTokens 本次调用允许的输入 Token 上限
     * @param generation 当前处理或使用的代次
     * @param timeoutSeconds 操作允许的最长秒数
     * @param collection 集合本身或本次选中的集合资料
     * @param usePreferences 是否将个人写作偏好用于本次调用
     */
    public record Submit(Target target, String conversationId, Long expectedVersion, Task task, String text,
                         Selection selection, List<Reference> references, DefinitionRef capability,
                         DefinitionRef binding, String budgetRef,
                         long maxInputTokens, GenerationOptions generation, long timeoutSeconds,
                         @JsonInclude(JsonInclude.Include.NON_NULL) CollectionInput collection,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean usePreferences,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String prepareId) {
        public Submit(Target target, String conversationId, Long expectedVersion, Task task, String text,
                      Selection selection, List<Reference> references, DefinitionRef capability, DefinitionRef binding,
                      String budgetRef, long maxInputTokens, GenerationOptions generation, long timeoutSeconds,
                      CollectionInput collection, Boolean usePreferences) {
            this(target, conversationId, expectedVersion, task, text, selection, references, capability, binding,
                    budgetRef, maxInputTokens, generation, timeoutSeconds, collection, usePreferences, null);
        }

        public Submit withPrepareId(String id) {
            return new Submit(target, conversationId, expectedVersion, task, text, selection, references, capability, binding,
                    budgetRef, maxInputTokens, generation, timeoutSeconds, collection, usePreferences, id);
        }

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
            ContractChecks.optionalId(prepareId, "prepareId");
            if (prepareId != null && (task == null || !task.supportsPreparation())) {
                throw new IllegalArgumentException("Invalid prepared task");
            }
            references = references == null ? List.of() : ContractChecks.list(references, "references", 0, 4);
            ContractChecks.unique(references, "references");
            ContractChecks.optionalId(conversationId, "conversationId");
            if ((task == null) == (conversationId == null) || (conversationId == null) != (expectedVersion == null)
                    || collection != null && (task != null || selection.material() != Material.NONE || !references.isEmpty())
                    || task == Task.QUESTION || task != null && selection.material() == Material.NONE
                    || task != null && task.editsRange() && selection.material() != Material.RANGE
                    || (task != null && task.insertsAtCursor()) != (selection.material() == Material.INSERTION)
                    || task == Task.INLINE_COMPLETE && (selection.before() || selection.after() || !references.isEmpty())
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

    /**
     * 在文章中建立 AI 会话的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param chatProfile 创建会话时采用的聊天配置引用
     */
    public record CreateConversation(Target target, DefinitionRef chatProfile) {
        public CreateConversation {
            Objects.requireNonNull(target);
            if (chatProfile != null) {
                chatProfile.requireType("chat-profile");
            }
        }
    }

    /**
     * 文章与 AI 会话的关联。
     *
     * @param conversationId AI 会话标识
     * @param target 本次操作的目标文章或资源
     * @param title 文章标题或目标副本标题
     * @param chatProfile 创建会话时采用的聊天配置引用
     * @param hasCopiedHistory 该会话是否有复制来的历史
     */
    public record ConversationLink(String conversationId, Target target, String title, DefinitionRef chatProfile,
                                   boolean hasCopiedHistory) {
        public ConversationLink(String conversationId, Target target, String title, DefinitionRef chatProfile) {
            this(conversationId, target, title, chatProfile, false);
        }
    }

    /**
     * 文章 AI 操作的受理结果。
     *
     * @param key 定位记录或恢复原操作所用的键
     * @param invocationId AI 调用标识
     * @param acceptedAt 操作受理时间
     * @param conversationId AI 会话标识
     * @param task 本次执行的写作任务类型
     * @param selection 本次固定的文章、范围或资料选择
     */
    public record Operation(String key, String invocationId, Instant acceptedAt, String conversationId, Task task,
                            Selection selection,
                            @JsonInclude(JsonInclude.Include.NON_NULL) ActionConfigurations.Active action) {
        public Operation(String key, String invocationId, Instant acceptedAt, String conversationId, Task task, Selection selection) {
            this(key, invocationId, acceptedAt, conversationId, task, selection, null);
        }
    }

    public record TaskAvailability(Task task, boolean available, String reason, ActionConfigurations.Active action,
                                   boolean includeBefore, boolean includeAfter,
                                   @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean templateTrialAvailable) {
        public TaskAvailability(Task task, boolean available, String reason, ActionConfigurations.Active action,
                                boolean includeBefore, boolean includeAfter) {
            this(task, available, reason, action, includeBefore, includeAfter, false);
        }
    }

    public record TaskPreview(Selection selection, PreparedActionService.Preview preparation,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Submit request) {
        public TaskPreview(Selection selection, PreparedActionService.Preview preparation) {
            this(selection, preparation, null);
        }
    }

    /**
     * 确认采纳 AI 提案及选择保存位置的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param invocationId AI 调用标识
     * @param resultDigest 用于确认提案或步骤结果的摘要
     * @param destination 操作结果的保存位置
     * @param edited 用户修改后的提案文本，未修改时使用原结果
     * @param title 文章标题或目标副本标题
     * @param editorInstance 编辑器实例标识
     * @param existing 选中的已有目标文章
     * @param existingBase 已有目标文章的版本基准
     * @param titleCandidate 选择的标题候选序号
     * @param translationPlacement 快捷翻译的应用位置，未指定时沿用任务默认行为
     */
    public record Apply(Target target, String invocationId, String resultDigest, Destination destination,
                        String edited, String title, String editorInstance, Target existing, Base existingBase,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Integer titleCandidate,
                        @JsonInclude(JsonInclude.Include.NON_NULL) TranslationPlacement translationPlacement) {
        public Apply(Target target, String invocationId, String resultDigest, Destination destination,
                     String edited, String title, String editorInstance, Target existing, Base existingBase,
                     Integer titleCandidate) {
            this(target, invocationId, resultDigest, destination, edited, title, editorInstance, existing, existingBase,
                    titleCandidate, null);
        }
        public Apply(Target target, String invocationId, String resultDigest, Destination destination,
                     String edited, String title, String editorInstance, Target existing, Base existingBase) {
            this(target, invocationId, resultDigest, destination, edited, title, editorInstance, existing, existingBase, null);
        }

        public Apply {
            Objects.requireNonNull(target);
            Objects.requireNonNull(destination);
            ContractChecks.id(invocationId, "invocationId");
            ContractChecks.digest(resultDigest, "resultDigest");
            if (titleCandidate != null) ContractChecks.range(titleCandidate, "titleCandidate", 0, 4);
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

    /**
     * 文章章节当前保存的摘要。
     *
     * @param headingId 章节标题节点标识
     * @param revisionNo 文章正文修订号
     * @param sectionDigest 用于复核章节内容的摘要
     * @param summary 面向列表或预览的摘要信息
     * @param stale 当前数据是否已落后于来源
     */
    public record SectionSummary(String headingId, long revisionNo, String sectionDigest, String summary,
                                 boolean stale) {
    }

    /**
     * 保存指定章节摘要的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param base 发起操作时固定的修订或草稿基准
     * @param headingId 章节标题节点标识
     * @param summary 用户确认保存的章节摘要文本
     */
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

    /**
     * AI 提案采纳后记录的成果及来源。
     *
     * @param invocationId AI 调用标识
     * @param resultVersion 本次提案或步骤结果的版本
     * @param resultDigest 用于确认提案或步骤结果的摘要
     * @param fragmentDigest 选定正文片段的摘要
     * @param appliedDocumentDigest 采纳后实际保存的正文摘要
     * @param edited 采纳时是否使用了用户编辑后的内容
     * @param destination 操作结果的保存位置
     * @param originalTarget 发起 AI 调用时所选的原文章
     * @param target 本次操作的目标文章或资源
     * @param articleVersion 文章资源版本
     * @param revisionNo 文章正文修订号
     * @param draftId 私有草稿标识
     * @param draftRevision 私有草稿修订号
     * @param sources 本次涉及的来源引用
     * @param policy 本次读取的交付约束
     */
    public record Adopted(String invocationId, long resultVersion, String resultDigest, String fragmentDigest,
                          String appliedDocumentDigest,
                          boolean edited, Destination destination, Target originalTarget, Target target,
                          Long articleVersion,
                          Long revisionNo, String draftId, Long draftRevision, List<SourceRef> sources,
                          String policy, @JsonInclude(JsonInclude.Include.NON_NULL) ContinuationChange continuation,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String copiedConversationId) {
        public Adopted(String invocationId, long resultVersion, String resultDigest, String fragmentDigest,
                       String appliedDocumentDigest, boolean edited, Destination destination, Target originalTarget,
                       Target target, Long articleVersion, Long revisionNo, String draftId, Long draftRevision,
                       List<SourceRef> sources, String policy, ContinuationChange continuation) {
            this(invocationId, resultVersion, resultDigest, fragmentDigest, appliedDocumentDigest, edited, destination,
                    originalTarget, target, articleVersion, revisionNo, draftId, draftRevision, sources, policy, continuation, null);
        }

        public Adopted(String invocationId, long resultVersion, String resultDigest, String fragmentDigest,
                       String appliedDocumentDigest, boolean edited, Destination destination, Target originalTarget,
                       Target target, Long articleVersion, Long revisionNo, String draftId, Long draftRevision,
                       List<SourceRef> sources, String policy) {
            this(invocationId, resultVersion, resultDigest, fragmentDigest, appliedDocumentDigest, edited, destination,
                    originalTarget, target, articleVersion, revisionNo, draftId, draftRevision, sources, policy, null);
        }
    }

    public record ContinuationChange(String nodeId, String insertedText, String preceding) {
    }

    public record Undo(Target target, String adoptionKey, String editorInstance) {
        public Undo {
            Objects.requireNonNull(target);
            ContractChecks.id(adoptionKey, "adoptionKey");
            ContractChecks.optionalId(editorInstance, "editorInstance");
        }
    }
}
