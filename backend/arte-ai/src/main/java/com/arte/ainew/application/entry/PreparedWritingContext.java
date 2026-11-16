package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.ActionMessageTemplate;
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
import java.util.HashMap;
import java.util.function.Function;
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

    Mono<List<ContextSnapshot>> assemble(Intent intent, WritingActionDefinition definition,
                                         ActionConfigurationService.Effective effective, boolean compareWithDefault,
                                         ContextBudget budget, ExecutionContext context, Instant now, Instant expiry) {
        var values = effective.values();
        var selections = new ArrayList<Selection>();
        selections.add(new Selection(Origin.TARGET, intent.target()));
        if (intent.before() != null && values.getOrDefault("includeBefore", tools.jackson.databind.node.BooleanNode.FALSE).asBoolean())
            selections.add(new Selection(Origin.BEFORE, intent.before()));
        if (intent.after() != null && values.getOrDefault("includeAfter", tools.jackson.databind.node.BooleanNode.FALSE).asBoolean())
            selections.add(new Selection(Origin.AFTER, intent.after()));
        for (var ref : intent.references()) selections.add(new Selection(Origin.USER_SELECTED, ref));
        return Mono.defer(() -> {
            var render = messages(intent, definition, effective);
            Function<List<Fragment>, List<ChatMessage>> baseline = compareWithDefault ? legacy(intent, definition, values) : null;
            return Flux.fromIterable(selections)
                    .concatMap(selection -> resources.resolve(selection.resource(), budget, context)
                            .map(fragment -> new MaterialInput(selection.role(), fragment)))
                    .collectList().map(materials -> snapshots(intent, definition, effective, budget, materials, render, baseline, now, expiry));
        });
    }

    private static Function<List<Fragment>, List<ChatMessage>> legacy(Intent intent, WritingActionDefinition definition,
                                                                    Map<String, JsonNode> values) {
        var system = message(ChatMessage.Role.SYSTEM, definition.systemMessage(values));
        var preference = values.get("instruction").asString();
        var style = values.get("style");
        String writingPreference = style != null && !style.asString().isBlank()
                ? "风格：" + style.asString() + "\n" + preference : preference;
        return fragments -> List.of(system, message(ChatMessage.Role.USER,
                ActionMessageInputs.userText(fragments, writingPreference, intent.instruction())));
    }

    private static Function<List<Fragment>, List<ChatMessage>> messages(Intent intent, WritingActionDefinition definition,
                                                                        ActionConfigurationService.Effective effective) {
        var values = effective.values();
        if (effective.messageTemplate() == null) return legacy(intent, definition, values);
        definition.systemMessage(values); // 复核任务定义约束的字数范围。
        var editor = effective.editor();
        var inputsPresent = new java.util.HashSet<String>();
        if (!intent.references().isEmpty()) inputsPresent.add("article.references");
        if (!intent.instruction().isEmpty()) inputsPresent.add("request.instruction");
        var compiled = ActionTemplateRenderer.compile(editor, effective.messageTemplate(), values, inputsPresent);
        return fragments -> {
            ActionMessageTemplate.Messages rendered = compiled.render(editor, variables(values, intent, fragments));
            return List.of(message(ChatMessage.Role.SYSTEM, rendered.system()), message(ChatMessage.Role.USER, rendered.user()));
        };
    }

    static Map<String, Object> variables(Map<String, JsonNode> values, Intent intent, List<Fragment> fragments) {
        var inputs = new HashMap<String, Object>();
        inputs.put("task.target_chars", values.get("minCharacters").asInt() + "–" + values.get("maxCharacters").asInt());
        inputs.put("preset.instruction", values.get("instruction").asString());
        inputs.put("request.instruction", intent.instruction());
        inputs.put("article.before", null);
        inputs.put("article.after", null);
        var references = new ArrayList<Map<String, Object>>();
        for (var fragment : fragments) {
            var source = ActionMessageInputs.source(fragment);
            switch (fragment.origin()) {
                case TARGET -> inputs.put("article.target", source);
                case BEFORE -> inputs.put("article.before", source);
                case AFTER -> inputs.put("article.after", source);
                case USER_SELECTED -> references.add(source);
                default -> throw new IllegalArgumentException("Unsupported writing material");
            }
        }
        inputs.put("article.references", references);
        return inputs;
    }

    private static List<ContextSnapshot> snapshots(Intent intent, WritingActionDefinition definition,
                                                     ActionConfigurationService.Effective effective, ContextBudget budget,
                                                     List<MaterialInput> materials, Function<List<Fragment>, List<ChatMessage>> render,
                                                     Function<List<Fragment>, List<ChatMessage>> baseline, Instant now, Instant expiry) {
        var fixed = new ArrayList<Fragment>();
        var truncations = new ArrayList<Truncation>();
        for (var material : materials) {
            if (material.role() != Origin.BEFORE && material.role() != Origin.AFTER)
                fixed.add(fragment(material, material.fragment().text()));
        }
        // 对比复用同一次资料读取，并按两组消息中较小的剩余额度分配前后文。
        long used = TextInputs.estimatedTokens(render.apply(fixed));
        if (baseline != null) used = Math.max(used, TextInputs.estimatedTokens(baseline.apply(fixed)));
        long remaining = Math.min(definition.adjacentTokenLimit(), budget.maxInputTokens() - used);
        if (remaining < 0) throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);
        var before = materials.stream().filter(item -> item.role() == Origin.BEFORE).findFirst();
        var after = materials.stream().filter(item -> item.role() == Origin.AFTER).findFirst();
        long beforeBudget = after.isEmpty() ? remaining : before.isEmpty() ? 0 : remaining * effective.values().get("beforePercent").asInt() / 100;
        var preceding = before.map(material -> excerpt(material, beforeBudget)).orElse(Excerpt.EMPTY);
        var following = after.map(material -> excerpt(material, remaining - preceding.cost())).orElse(Excerpt.EMPTY);
        var finalPreceding = before.map(material -> excerpt(material, remaining - following.cost())).orElse(Excerpt.EMPTY);
        if ((effective.messageTemplate() != null || baseline != null)
                && (before.isPresent() && finalPreceding.text().isEmpty() || after.isPresent() && following.text().isEmpty()))
            throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);
        before.ifPresent(material -> addAdjacent(fixed, truncations, material, finalPreceding));
        after.ifPresent(material -> addAdjacent(fixed, truncations, material, following));
        var candidate = snapshot(intent, definition, budget, fixed, truncations, render.apply(fixed), now, expiry,
                effective.messageTemplate() == null ? null : CanonicalJson.digest(effective.messageTemplate()));
        return baseline == null ? List.of(candidate)
                : List.of(candidate, snapshot(intent, definition, budget, fixed, truncations, baseline.apply(fixed), now, expiry, null));
    }

    private static ContextSnapshot snapshot(Intent intent, WritingActionDefinition definition, ContextBudget budget,
                                            List<Fragment> fixed, List<Truncation> truncations, List<ChatMessage> messages,
                                            Instant now, Instant expiry, String templateDigest) {
        long tokens = TextInputs.estimatedTokens(messages);
        if (tokens > budget.maxInputTokens() || messages.stream().mapToLong(ChatMessage::characterCount).sum() > ContractChecks.MAX_TEXT_CHARS)
            throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);
        return new ContextSnapshot(UUID.randomUUID().toString(), null, intent.binding(), messages, fixed, budget, tokens, true,
                TextInputs.TOKENIZER, truncations, TextInputs.preparedDigest(messages, fixed, truncations, definition.action(), templateDigest),
                now, expiry, null, List.of(), null, definition.action(), templateDigest);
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
