package com.arte.ai.application.context;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.ResourceContextAdapter;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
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

    public boolean discoversMaterials(ResourceSelection selection) {
        var adapter = adapters.get(selection.resourceType());
        return adapter != null && adapter.discoversMaterials(selection);
    }

    public boolean mayOmitDiscovery(ResourceSelection selection) {
        var adapter = adapters.get(selection.resourceType());
        return adapter != null && adapter.mayOmitDiscovery(selection);
    }

    public Mono<List<ResourceVersionRef>> prepare(List<ResourceSelection> selections, String question, ExecutionContext context) {
        return Flux.fromIterable(selections).concatMap(selection -> {
            if (!discoversMaterials(selection)) return pin(List.of(selection), context);
            return adapter(selection.resourceType()).discover(selection, question, context)
                    .filter(refs -> (!refs.isEmpty() || mayOmitDiscovery(selection)) && refs.stream().allMatch(ref -> ref.contentDigest() != null
                            && selection.resourceType().equals(ref.resourceType()) && selection.resourceId().equals(ref.resourceId())
                            && selection.version().equals(ref.version()) && java.util.Objects.equals(selection.draftId(), ref.draftId())
                            && java.util.Objects.equals(selection.draftRevision(), ref.draftRevision())))
                    .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_ARTICLE_NO_MATCH)));
        }).flatMapIterable(java.util.function.Function.identity()).distinct().collectList().map(List::copyOf);
    }

    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return Mono.defer(() -> verifyResolved(ref, adapter(ref.resourceType()).resolve(ref, budget, context)));
    }

    public Mono<List<ContextSnapshot.Fragment>> resolveBatch(List<ResourceVersionRef> refs, ContextBudget budget, ExecutionContext context) {
        return Mono.defer(() -> Flux.fromIterable(groups(refs).entrySet()).concatMap(group ->
                        adapter(group.getKey()).resolveBatch(group.getValue(), budget, context).flatMapMany(fragments -> {
                            if (fragments.size() != group.getValue().size()) return Flux.error(unavailable());
                            return Flux.range(0, fragments.size()).concatMap(i ->
                                    verifyResolved(group.getValue().get(i), Mono.just(fragments.get(i))));
                        }))
                .collectMap(fragment -> fragment.source().resource())
                .map(byRef -> refs.stream().map(byRef::get).toList()));
    }

    ResourceContextAdapter.MaterialFit materialFit(ResourceVersionRef ref) {
        var adapter = adapters.get(ref.resourceType());
        return adapter == null ? ResourceContextAdapter.MaterialFit.LEGACY : adapter.materialFit(ref);
    }

    private static Mono<ContextSnapshot.Fragment> verifyResolved(ResourceVersionRef ref, Mono<ContextSnapshot.Fragment> resolved) {
        return resolved.switchIfEmpty(Mono.error(unavailable())).map(fragment -> {
            if (!fragment.source().resource().equals(ref) || fragment.truncated()
                    || !fragment.source().excerptDigest().equals(CanonicalJson.sha256(fragment.text()))) {
                throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
            }
            return fragment;
        });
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
        if (snapshot.preparedAction() != null && snapshot.sources().size() == 1 && snapshot.fragments().size() == 1) {
            var fragment = snapshot.fragments().getFirst();
            var ref = fragment.source().resource();
            if (ref.equals(snapshot.sources().getFirst().resource())) {
                return Mono.defer(() -> verifyResolved(ref, adapter(ref.resourceType()).resolveForAdmission(ref, snapshot.budget(), context))
                        .doOnNext(resolved -> requireExcerpt(snapshot, fragment, resolved)).then());
            }
        }
        return authorize(snapshot.sources(), Purpose.ADMISSION, context)
                .then(resolveBatch(snapshot.fragments().stream().map(fragment -> fragment.source().resource()).toList(),
                        snapshot.budget(), context))
                .doOnNext(resolved -> {
                    for (int i = 0; i < resolved.size(); i++) {
                        requireExcerpt(snapshot, snapshot.fragments().get(i), resolved.get(i));
                    }
                }).then();
    }

    private static void requireExcerpt(ContextSnapshot snapshot, ContextSnapshot.Fragment fragment, ContextSnapshot.Fragment resolved) {
        boolean matches = snapshot.preparedAction() != null && fragment.origin() == ContextSnapshot.Origin.BEFORE
                ? resolved.text().endsWith(fragment.text()) : resolved.text().startsWith(fragment.text());
        if (fragment.originalCharacters() != resolved.text().length() || !matches) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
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
