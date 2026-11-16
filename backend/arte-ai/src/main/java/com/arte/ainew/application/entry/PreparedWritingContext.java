package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.PreparedActionService.Intent;
import com.arte.ainew.api.entry.PreparedActionService.Material;
import com.arte.ainew.api.entry.WritingActionDefinition;
import com.arte.ainew.application.context.ResourceContexts;
import com.arte.ainew.application.support.ActionMessageInputs;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.application.support.TextInputs;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.context.ContextSnapshot.Fragment;
import com.arte.ainew.pojo.context.ContextSnapshot.Origin;
import com.arte.ainew.pojo.context.ContextSnapshot.Truncation;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.pojo.reference.ResourceVersionRef;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.arte.core.enums.ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED;

/**
 * 准备写作上下文
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
final class PreparedWritingContext {

    private final ResourceContexts resources;

    private record Selection(Origin role, ResourceVersionRef resource) {
    }

    private record MaterialInput(Origin role, Fragment fragment) {
    }

    private record Excerpt(String text, long cost) {
        private static final Excerpt EMPTY = new Excerpt("", 0);
    }

    PreparedWritingContext(ResourceContexts resources) {
        this.resources = resources;
    }

    Mono<ContextSnapshot> assemble(Intent intent, WritingActionDefinition definition, Map<String, JsonNode> values,
                                   ContextBudget budget, ExecutionContext context, Instant now, Instant expiry) {
        var selections = new ArrayList<Selection>();
        selections.add(new Selection(Origin.TARGET, intent.target()));
        if (intent.before() != null && values.getOrDefault("includeBefore", tools.jackson.databind.node.BooleanNode.FALSE).asBoolean())
            selections.add(new Selection(Origin.BEFORE, intent.before()));
        if (intent.after() != null && values.getOrDefault("includeAfter", tools.jackson.databind.node.BooleanNode.FALSE).asBoolean())
            selections.add(new Selection(Origin.AFTER, intent.after()));
        for (var ref : intent.references()) selections.add(new Selection(Origin.USER_SELECTED, ref));
        return Flux.fromIterable(selections)
                .concatMap(selection -> resources.resolve(selection.resource(), budget, context)
                        .map(fragment -> new MaterialInput(selection.role(), fragment)))
                .collectList().map(materials -> snapshot(intent, definition, values, budget, materials, now, expiry));
    }

    private static ContextSnapshot snapshot(Intent intent, WritingActionDefinition definition, Map<String, JsonNode> values,
                                            ContextBudget budget, List<MaterialInput> materials, Instant now, Instant expiry) {
        var system = message(ChatMessage.Role.SYSTEM, definition.systemMessage(values));
        var preference = values.get("instruction").asString();
        var style = values.get("style");
        if (style != null && !style.asString().isBlank()) preference = "风格：" + style.asString() + "\n" + preference;
        var fixed = new ArrayList<Fragment>();
        var truncations = new ArrayList<Truncation>();
        for (var material : materials) {
            if (material.role() != Origin.BEFORE && material.role() != Origin.AFTER)
                fixed.add(fragment(material, material.fragment().text()));
        }
        // 先为固定目标和显式参考资料留足空间，再划分相邻资料的额度。
        var base = List.of(system, message(ChatMessage.Role.USER, ActionMessageInputs.userText(fixed, preference, intent.instruction())));
        long remaining = Math.min(definition.adjacentTokenLimit(), budget.maxInputTokens() - TextInputs.estimatedTokens(base));
        if (remaining < 0) throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);
        var before = materials.stream().filter(item -> item.role() == Origin.BEFORE).findFirst();
        var after = materials.stream().filter(item -> item.role() == Origin.AFTER).findFirst();
        long beforeBudget = after.isEmpty() ? remaining : before.isEmpty() ? 0 : remaining * values.get("beforePercent").asInt() / 100;
        var preceding = before.map(material -> excerpt(material, beforeBudget)).orElse(Excerpt.EMPTY);
        var following = after.map(material -> excerpt(material, remaining - preceding.cost())).orElse(Excerpt.EMPTY);
        // 任一侧用不完的额度可补给另一侧，仍保持实际发送的总字节上限。
        var finalPreceding = before.map(material -> excerpt(material, remaining - following.cost())).orElse(Excerpt.EMPTY);
        before.ifPresent(material -> addAdjacent(fixed, truncations, material, finalPreceding));
        after.ifPresent(material -> addAdjacent(fixed, truncations, material, following));
        var messages = List.of(system, message(ChatMessage.Role.USER, ActionMessageInputs.userText(fixed, preference, intent.instruction())));
        long tokens = TextInputs.estimatedTokens(messages);
        if (tokens > budget.maxInputTokens() || messages.stream().mapToLong(ChatMessage::characterCount).sum() > ContractChecks.MAX_TEXT_CHARS)
            throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);
        return new ContextSnapshot(UUID.randomUUID().toString(), null, intent.binding(), messages, fixed, budget, tokens, true,
                TextInputs.TOKENIZER, truncations, TextInputs.preparedDigest(messages, fixed, truncations, definition.action()),
                now, expiry, null, List.of(), null, definition.action());
    }

    static List<Material> preview(ContextSnapshot snapshot) {
        return snapshot.fragments().stream().map(fragment ->
                new Material(fragment.origin(), fragment.source(), fragment.text().length(),
                        fragment.text().substring(0, fragment.text().offsetByCodePoints(0,
                                Math.min(512, fragment.text().codePointCount(0, fragment.text().length())))))).toList();
    }

    private static Excerpt excerpt(MaterialInput material, long limit) {
        String original = material.fragment().text();
        long overhead = CanonicalJson.encode(CanonicalJson.fields("citationId", citationId(material), "text", ""))
                .getBytes(StandardCharsets.UTF_8).length - 4 - 2; // 替换原字段的 null，字符串引号由 encodedTextBytes 计入。
        if (limit <= overhead) return Excerpt.EMPTY;
        String text = fit(original, limit - overhead, material.role() == Origin.BEFORE);
        return text.isBlank() ? Excerpt.EMPTY : new Excerpt(text, overhead + encodedTextBytes(text));
    }

    private static void addAdjacent(List<Fragment> fragments, List<Truncation> truncations, MaterialInput material, Excerpt excerpt) {
        String text = excerpt.text();
        if (!text.isEmpty()) fragments.add(fragment(material, text));
        long omitted = material.fragment().text().length() - text.length();
        if (omitted > 0)
            truncations.add(new Truncation(citationId(material), ContextSnapshot.TruncationReason.CAPACITY, omitted));
    }

    private static String fit(String original, long maxBytes, boolean suffix) {
        int low = 0;
        int high = (int) Math.min(original.codePointCount(0, original.length()), maxBytes);
        while (low < high) {
            int mid = (low + high + 1) / 2;
            if (encodedTextBytes(edge(original, mid, suffix)) <= maxBytes) low = mid;
            else high = mid - 1;
        }
        return edge(original, low, suffix);
    }

    private static String edge(String text, int length, boolean suffix) {
        return suffix ? text.substring(text.offsetByCodePoints(text.length(), -length))
                : text.substring(0, text.offsetByCodePoints(0, length));
    }

    private static int encodedTextBytes(String text) {
        return CanonicalJson.encode(text).getBytes(StandardCharsets.UTF_8).length;
    }

    private static Fragment fragment(MaterialInput input, String text) {
        return new Fragment(input.role(), new SourceRef(citationId(input), input.fragment().source().resource(),
                CanonicalJson.sha256(text)), text, input.fragment().text().length());
    }

    private static String citationId(MaterialInput input) {
        return CanonicalJson.digest(CanonicalJson.fields("role", input.role(), "resource", input.fragment().source().resource()));
    }

    private static ChatMessage message(ChatMessage.Role role, String text) {
        if (text.length() > ContractChecks.MAX_TEXT_CHARS) throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);
        return new ChatMessage(UUID.randomUUID().toString(), role, List.of(new ChatMessage.Text(text)), List.of(), null);
    }
}
