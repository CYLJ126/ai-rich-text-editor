package com.arte.ai.application.support;

import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 单条用户输入及可信历史上下文规则
 * <p>
 * 估算明确标记为估算，不假装供应商 tokenizer 或计费用量。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
@Slf4j
public final class TextInputs {

    public static final String TOKENIZER = "utf8-estimate-v1";

    /**
     * 为角色标记、消息边界等额外信息粗略预留的固定 Token 开销。
     * 整组消息仅加一次，不按消息条数累加；64 是人为设定的估算余量，没有精确的模型依据。
     * 仅用于上下文容量估算，不代表供应商实际 Token 用量或计费用量。
     */
    private static final long ESTIMATED_MESSAGE_OVERHEAD = 64L;

    private TextInputs() {
    }

    /**
     * 核验耐久调用引用的实际输入，禁止在重放或重新生成时用另一份历史、绑定或消息替代原快照。
     * 保留时间到期不等于字节已删除；新调用的当前资格和容量仍由协调器检查。
     */
    public static void requireActualSnapshot(Invocation invocation, ContextSnapshot snapshot) {
        if (!(invocation.request().input() instanceof GenerationRequest generation)
                || !snapshot.snapshotId().equals(invocation.contextSnapshotId())
                || !snapshot.modelBinding().equals(invocation.request().binding())
                || !snapshot.messages().equals(generation.messages())
                || !generation.sources().equals(snapshot.sources())
                || (snapshot.preparedAction() != null && !snapshot.preparedAction().equals(generation.action()))
                || !snapshot.contentDigest().equals(snapshotDigest(snapshot))) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
        Invocation.ConversationLink link = invocation.conversation();
        // 重新生成沿用原问题位置的历史，历史版本可早于这次新调用的受理版本。
        ContextRequest.HistorySelection history = snapshot.history();
        if (link != null && history != null && (!history.conversationId().equals(link.conversationId())
                || history.conversationVersion() > link.conversationVersion())) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
    }

    public static void validate(List<ChatMessage> messages, AiProperties.Limits limits) {
        if (messages.size() != 1 || messages.getFirst().content().stream().anyMatch(part -> !(part instanceof ChatMessage.Text))) {
            throw new AdmissionException(ResultCodeEnum.AI_ONLY_SINGLE_USER_TEXT_SUPPORTED);
        }
        validateContext(messages, limits);
    }

    /**
     * 仅供受信组装器及已保存快照复核；HTTP 调用方仍只能提交一个 USER 文本。
     */
    public static void validateContext(List<ChatMessage> messages, AiProperties.Limits limits) {
        validateContext(messages, limits, false);
    }

    public static void validateContext(List<ChatMessage> messages, AiProperties.Limits limits, boolean assistant) {
        int offset = assistant ? 1 : 0;
        int chatSize = messages.size() - offset;
        if (chatSize < 1 || chatSize > 21 || chatSize % 2 != 1) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = messages.get(i);
            ChatMessage.Role expected = i < offset ? ChatMessage.Role.SYSTEM
                    : (i - offset) % 2 == 0 ? ChatMessage.Role.USER : ChatMessage.Role.ASSISTANT;
            if (message.role() != expected
                    || !message.toolCalls().isEmpty() || message.toolCallId() != null
                    || message.content().stream().anyMatch(part -> !(part instanceof ChatMessage.Text)
                    && !(expected == ChatMessage.Role.USER && part instanceof ChatMessage.Artifact image
                    && image.modality() == ChatMessage.Modality.IMAGE))) {
                throw new AdmissionException(ResultCodeEnum.AI_ONLY_SINGLE_USER_TEXT_SUPPORTED);
            }
        }
        // 输入字节长度超出限制
        if (utf8Bytes(messages) > limits.maxInputBytes()) {
            throw new AdmissionException(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED);
        }
    }

    /**
     * 计算输入消息的 UTF-8 字节数。
     *
     * @param messages 消息列表
     * @return 字节数
     */
    public static long utf8Bytes(List<ChatMessage> messages) {
        return messages.stream().flatMap(message -> message.content().stream())
                .filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast)
                .mapToLong(part -> part.text().getBytes(StandardCharsets.UTF_8).length).sum();
    }

    /**
     * 按文本 UTF-8 字节数加一次固定开销估算输入 Token，用于上下文容量检查。
     * 此公式未使用模型 tokenizer，不能准确反映多轮消息的协议开销。
     *
     * @param messages 消息列表
     * @return 估算的 token 数量
     */
    public static long estimatedTokens(List<ChatMessage> messages) {
        return Math.addExact(ESTIMATED_MESSAGE_OVERHEAD, utf8Bytes(messages));
    }

    /**
     * 消息 ID 为服务端分配的身份，首批无工具时不进入实际文本语义摘要。
     */
    public static Object semanticMessages(List<ChatMessage> messages) {
        return messages.stream().map(message -> message.content().stream().allMatch(ChatMessage.Text.class::isInstance)
                ? CanonicalJson.fields("role", message.role(),
                "textParts", message.content().stream().map(part -> ((ChatMessage.Text) part).text()).toList())
                : CanonicalJson.fields("role", message.role(), "content", message.content())).toList();
    }

    public static String contentDigest(List<ChatMessage> messages) {
        return CanonicalJson.digest(semanticMessages(messages));
    }

    /**
     * 可在用户角色下传递的资料。JSON 编码保持内容与标识边界。
     */
    public static ChatMessage.Text resourcePart(ContextSnapshot.Fragment fragment) {
        return new ChatMessage.Text(resourceText(fragment));
    }

    public static String resourceText(ContextSnapshot.Fragment fragment) {
        if (ResourceSelection.CHAT_DOCUMENT.equals(fragment.source().resource().resourceType())) {
            return "\n" + CanonicalJson.encode(CanonicalJson.fields(
                    "role", fragment.origin(), "sourceKind", "USER_UPLOADED_DOCUMENT_TEXT",
                    "citationId", fragment.source().citationId(), "text", fragment.text())) + "\n";
        }
        return "\n" + CanonicalJson.encode(CanonicalJson.fields(
                "role", fragment.origin(), "citationId", fragment.source().citationId(), "text", fragment.text())) + "\n";
    }

    /**
     * Turn 只保存用户显式输入。
     */
    public static ChatMessage.Text rewritePart(String text) {
        return new ChatMessage.Text(CanonicalJson.encode(CanonicalJson.fields("originalAnswer", text)));
    }

    public static ChatMessage userMessage(ContextSnapshot snapshot) {
        ChatMessage message = snapshot.messages().getLast();
        if (snapshot.preparedAction() != null) {
            if (snapshot.actionTemplateDigest() == null) ActionMessageInputs.verify(snapshot, message);
            else ActionMessageInputs.verifyTemplate(snapshot, message);
            return message;
        }
        int userParts = message.content().size() - snapshot.fragments().size();
        if (userParts <= 0 || !message.content().subList(userParts, message.content().size())
                .equals(snapshot.fragments().stream().map(TextInputs::resourcePart).toList())) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
        if (snapshot.lineage() != null && snapshot.lineage().rewriteSource() != null) userParts--;
        if (userParts <= 0) throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        if (userParts == message.content().size()) return message;
        return new ChatMessage(message.messageId(), message.role(), message.content().subList(0, userParts), List.of(), null);
    }

    public static String snapshotDigest(List<ChatMessage> messages, List<ContextSnapshot.Fragment> fragments,
                                        List<ContextSnapshot.Truncation> truncations, List<SourceRef> historySources) {
        if (fragments.isEmpty() && truncations.isEmpty() && historySources.isEmpty()) {
            return contentDigest(messages);
        }
        return CanonicalJson.digest(CanonicalJson.fields("messages", semanticMessages(messages),
                "fragments", fragments, "truncations", truncations, "historySources", historySources));
    }

    public static String snapshotDigest(List<ChatMessage> messages, List<ContextSnapshot.Fragment> fragments,
                                        List<ContextSnapshot.Truncation> truncations, List<SourceRef> historySources,
                                        com.arte.ai.pojo.context.ChatLineage lineage) {
        String legacy = snapshotDigest(messages, fragments, truncations, historySources);
        return lineage == null ? legacy : CanonicalJson.digest(CanonicalJson.fields("input", legacy, "lineage", lineage));
    }

    public static String preparedDigest(List<ChatMessage> messages, List<ContextSnapshot.Fragment> fragments,
                                        List<ContextSnapshot.Truncation> truncations, DefinitionRef action) {
        return preparedDigest(messages, fragments, truncations, action, null);
    }

    public static String preparedDigest(List<ChatMessage> messages, List<ContextSnapshot.Fragment> fragments,
                                        List<ContextSnapshot.Truncation> truncations, DefinitionRef action, String templateDigest) {
        String input = snapshotDigest(messages, fragments, truncations, List.of());
        return CanonicalJson.digest(templateDigest == null ? CanonicalJson.fields("input", input, "action", action)
                : CanonicalJson.fields("input", input, "action", action, "template", templateDigest));
    }

    private static String snapshotDigest(ContextSnapshot snapshot) {
        return snapshot.preparedAction() == null
                ? snapshotDigest(snapshot.messages(), snapshot.fragments(), snapshot.truncations(), snapshot.historySources(), snapshot.lineage())
                : preparedDigest(snapshot.messages(), snapshot.fragments(), snapshot.truncations(), snapshot.preparedAction(), snapshot.actionTemplateDigest());
    }

    public static void verify(ContextSnapshot snapshot, ResolvedBinding binding, AiProperties.Limits limits) {
        validateContext(snapshot.messages(), limits, snapshot.hasSystemMessage());
        userMessage(snapshot);
        boolean invalidSources = snapshot.fragments().stream().anyMatch(fragment ->
                (fragment.origin() != ContextSnapshot.Origin.USER_SELECTED && fragment.origin() != ContextSnapshot.Origin.TARGET
                        && (snapshot.preparedAction() == null || fragment.origin() != ContextSnapshot.Origin.BEFORE
                        && fragment.origin() != ContextSnapshot.Origin.AFTER))
                        || !fragment.source().excerptDigest().equals(CanonicalJson.sha256(fragment.text()))
                        || fragment.truncated() && (fragment.origin() == ContextSnapshot.Origin.TARGET
                        || fragment.source().resource().rangeRef() == null));
        int chatSize = snapshot.messages().size() - (snapshot.hasSystemMessage() ? 1 : 0);
        if (!snapshot.modelBinding().equals(binding.definition())
                || chatSize != (snapshot.history() == null ? 1 : snapshot.history().turnIds().size() * 2 + 1)
                || snapshot.assistant() != null && snapshot.assistant().trialId() != null && snapshot.history() != null
                || invalidSources || snapshot.sources().size() > com.arte.ai.common.validation.ContractChecks.MAX_ITEMS
                || snapshot.fragments().stream().filter(fragment -> fragment.origin() == ContextSnapshot.Origin.TARGET).count() > 1
                || snapshot.budget().contextWindowTokens() != binding.contextWindowTokens()
                || snapshot.budget().reservedToolTokens() != 0
                || !snapshot.contentDigest().equals(snapshotDigest(snapshot))
                || snapshot.inputTokens() != estimatedTokens(snapshot.messages()) || !snapshot.estimatedTokens()
                || !TOKENIZER.equals(snapshot.tokenizerVersion())) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
        if (snapshot.inputTokens() > snapshot.budget().maxInputTokens()) {
            log.info("SnapshotId: {} - Context capacity exceeded: {} > {}", snapshot.snapshotId(), snapshot.inputTokens(), snapshot.budget().maxInputTokens());
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }
    }
}
