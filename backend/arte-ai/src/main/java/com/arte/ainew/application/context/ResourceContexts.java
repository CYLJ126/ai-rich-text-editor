package com.arte.ainew.application.context;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.context.ResourceSelection;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.ainew.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 固定来源解析和当前资格检查。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ResourceContexts {

    public static final int MAX_REFERENCES = 50;
    public static final ResourceContexts EMPTY = new ResourceContexts(List.of());

    private final Map<String, ResourceContextAdapter> adapters;

    public ResourceContexts(List<ResourceContextAdapter> adapters) {
        this.adapters = adapters.stream().collect(Collectors.toUnmodifiableMap(ResourceContextAdapter::resourceType, adapter -> adapter));
    }

    public Mono<List<ResourceVersionRef>> pin(List<ResourceSelection> selections, ExecutionContext context) {
        return Flux.fromIterable(selections)
                .concatMap(selection -> Mono.defer(() -> adapter(selection.resourceType()).pin(selection, context))
                        .filter(ref -> ref.contentDigest() != null && selection.matches(ref))
                        .switchIfEmpty(Mono.error(unavailable())))
                .distinct().collectList().map(List::copyOf);
    }

    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return Mono.defer(() -> adapter(ref.resourceType()).resolve(ref, budget, context)
                .switchIfEmpty(Mono.error(unavailable()))
                .map(fragment -> {
                    if (!fragment.source().resource().equals(ref) || fragment.truncated()
                            || !fragment.source().excerptDigest().equals(CanonicalJson.sha256(fragment.text()))) {
                        throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                    }
                    return fragment;
                }));
    }

    public Mono<Void> authorize(List<SourceRef> sources, Purpose purpose, ExecutionContext context) {
        return authorizeReferences(sources.stream().map(SourceRef::resource).distinct().toList(), purpose, context);
    }

    public Mono<Void> authorizeReferences(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return Mono.defer(() -> Flux.fromIterable(groups(refs).entrySet())
                .concatMap(entry -> adapter(entry.getKey()).authorize(entry.getValue(), purpose, context)).then());
    }

    /**
     * 校验受理的实际摘录来自已授权的固定范围。准备动作的前文从靠近目标的末端保留，其余裁剪保留开头。
     */
    public Mono<Void> verifyForAdmission(ContextSnapshot snapshot, ExecutionContext context) {
        return authorize(snapshot.sources(), Purpose.ADMISSION, context)
                .thenMany(Flux.fromIterable(snapshot.fragments()).concatMap(fragment ->
                        resolve(fragment.source().resource(), snapshot.budget(), context).doOnNext(resolved -> {
                            boolean matches = snapshot.preparedAction() != null && fragment.origin() == ContextSnapshot.Origin.BEFORE
                                    ? resolved.text().endsWith(fragment.text()) : resolved.text().startsWith(fragment.text());
                            if (fragment.originalCharacters() != resolved.text().length() || !matches) {
                                throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                            }
                        }))).then();
    }

    public void requireInCurrentTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        groups(refs).forEach((type, selection) -> adapter(type).requireInCurrentTransaction(selection, purpose, context));
    }

    public Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return Mono.defer(() -> Flux.fromIterable(groups(refs).entrySet())
                .concatMap(entry -> adapter(entry.getKey()).requireInReactiveTransaction(entry.getValue(), purpose, context)).then());
    }

    private Map<String, List<ResourceVersionRef>> groups(List<ResourceVersionRef> refs) {
        if (refs.stream().distinct().limit(MAX_REFERENCES + 1L).count() > MAX_REFERENCES) {
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }
        return refs.stream().distinct().collect(Collectors.groupingBy(ResourceVersionRef::resourceType, TreeMap::new, Collectors.toList()));
    }

    private ResourceContextAdapter adapter(String type) {
        ResourceContextAdapter adapter = adapters.get(type);
        if (adapter == null) {
            throw unavailable();
        }
        return adapter;
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("AI source unavailable");
    }
}
