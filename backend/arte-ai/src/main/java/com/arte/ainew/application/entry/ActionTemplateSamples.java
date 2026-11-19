package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.ActionTemplateSample;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.core.pojo.reference.ResourceVersionRef;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.arte.core.enums.ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID;

/**
 * 固定示例与普通资料使用相同的摘要、权限检查入口及裁剪规则。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 14:00 ✾
 */
public final class ActionTemplateSamples implements ResourceContextAdapter {

    private static final String TYPE = "action-template-sample";
    private final Map<String, ActionTemplateSample> samples;

    public ActionTemplateSamples(List<ActionTemplateSample> samples) {
        this.samples = samples.stream().collect(Collectors.toUnmodifiableMap(ActionTemplateSample::sampleId, Function.identity()));
    }

    public record SampleInfo(String sampleId, String title, String version) {
    }

    public List<SampleInfo> catalog(String entryId) {
        return samples.values().stream().filter(sample -> entryId.equals(sample.entryId()))
                .sorted(java.util.Comparator.comparing(ActionTemplateSample::sampleId))
                .map(value -> new SampleInfo(value.sampleId(), value.title(), value.version())).toList();
    }

    public ActionTemplateSample get(String entryId, String id) {
        var sample = samples.get(id);
        if (sample == null || !entryId.equals(sample.entryId())) throw unavailable();
        return sample;
    }

    public ResourceVersionRef reference(ActionTemplateSample sample, String role) {
        var text = text(sample, role);
        return text == null ? null : new ResourceVersionRef(TYPE, sample.sampleId(), sample.version(),
                null, role, CanonicalJson.sha256(text));
    }

    @Override
    public String resourceType() {
        return TYPE;
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return Mono.fromSupplier(() -> {
            var text = resolveExact(ref);
            return new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED,
                    new SourceRef(CanonicalJson.digest(ref), ref, ref.contentDigest()), text, text.length());
        });
    }

    @Override
    public Mono<Void> authorize(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return Mono.fromRunnable(() -> requireInCurrentTransaction(refs, purpose, context));
    }

    @Override
    public void requireInCurrentTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        refs.forEach(this::resolveExact);
    }

    @Override
    public Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return authorize(refs, purpose, context);
    }

    private String resolveExact(ResourceVersionRef ref) {
        var sample = samples.get(ref.resourceId());
        if (sample == null || ref.rangeRef() == null || !ref.equals(reference(sample, ref.rangeRef())))
            throw unavailable();
        return text(sample, ref.rangeRef());
    }

    private static String text(ActionTemplateSample sample, String role) {
        return switch (role) {
            case "target" -> sample.target();
            case "before" -> sample.before();
            case "after" -> sample.after();
            default -> throw unavailable();
        };
    }

    private static AdmissionException unavailable() {
        return new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID);
    }
}
