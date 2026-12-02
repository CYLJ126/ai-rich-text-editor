package com.arte.app.service.base;

import com.arte.app.api.base.TagService;
import com.arte.app.common.enums.TagTypeEnum;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagPo;
import com.arte.app.pojo.base.param.TagParam;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 个人标签查询和写入
 *
 * @author zhangsc
 * @since 2025-02-08
 */
@Service
public class TagServiceImpl implements TagService {
    private final PublicTransactionRunner transactions;
    private final R2dbcPrivateTagStore tagStore;
    private final R2dbcPrivateTagRelationStore relationStore;

    public TagServiceImpl(DatabaseClient databaseClient, PublicTransactionRunner transactions) {
        this.transactions = transactions;
        this.tagStore = new R2dbcPrivateTagStore(databaseClient);
        this.relationStore = new R2dbcPrivateTagRelationStore(databaseClient);
    }

    @Override
    public Mono<List<TagDto>> listTags(String owner, TagParam param) {
        return tagStore.list(owner, param, param.getFatherIds(), false).collectList();
    }

    @Override
    public Mono<List<TagDto>> listRecursive(String owner, TagParam param) {
        return transactions.readOnly(() -> {
            Set<Integer> requestedParents = param.getFatherIds() == null ? Set.of() : param.getFatherIds();
            if (!requestedParents.isEmpty() || param.getTagTypes() == null || param.getTagTypes().isEmpty()) {
                return tree(owner, param, requestedParents);
            }
            List<String> names = param.getTagTypes().stream().map(TagTypeEnum::getDescription).toList();
            return tagStore.findIdsByNames(owner, names).collectList()
                    .flatMap(ids -> ids.isEmpty() ? Mono.just(List.of()) : tree(owner, param, new HashSet<>(ids)));
        });
    }

    private Mono<List<TagDto>> tree(String owner, TagParam param, Set<Integer> parents) {
        return tagStore.list(owner, param, parents, true).collectList().flatMap(tags -> {
            if (tags.isEmpty() || param.getSourceId() == null) {
                return Mono.just(toTree(tags, parents, Set.of()));
            }
            return relationStore.findLinkedTagIds(owner, param.getSourceId())
                    .collect(Collectors.toSet()).map(checked -> toTree(tags, parents, checked));
        });
    }

    private List<TagDto> toTree(List<TagDto> tags, Set<Integer> parents, Set<Integer> checked) {
        Map<Integer, TagDto> byId = tags.stream().collect(Collectors.toMap(TagPo::getId, Function.identity()));
        List<TagDto> roots = new ArrayList<>();
        for (TagDto tag : tags) {
            if (checked.contains(tag.getId())) {
                tag.setChecked(true);
            }
            if (tag.getFatherId() == null || parents.contains(tag.getFatherId())) {
                roots.add(tag);
                continue;
            }
            TagDto parent = byId.get(tag.getFatherId());
            if (parent != null) {
                if (parent.getChildren() == null) {
                    parent.setChildren(new ArrayList<>());
                }
                parent.getChildren().add(tag);
            }
        }
        return roots;
    }

    @Override
    public Mono<Boolean> addTag(String owner, TagDto tag) {
        return transactions.required(() -> lockOwner(owner).flatMap(ignored -> ownedParent(owner, tag.getFatherId()))
                .filter(Boolean::booleanValue).flatMap(ignored -> nextOrder(owner, tag))
                .flatMap(order -> tagStore.insert(owner, tag, order).map(rows -> rows == 1))
                .defaultIfEmpty(false));
    }

    private Mono<Integer> nextOrder(String owner, TagDto tag) {
        if (tag.getOrderId() != null) {
            return Mono.just(tag.getOrderId());
        }
        return tagStore.nextOrder(owner, tag.getFatherId());
    }

    @Override
    public Mono<Boolean> updateTag(String owner, TagDto tag) {
        if (tag.getId() == null) {
            return Mono.just(false);
        }
        return transactions.required(() -> lockOwner(owner).flatMap(ignored -> ownedParent(owner, tag.getFatherId()))
                .filter(Boolean::booleanValue).flatMap(ignored -> noCycle(owner, tag))
                .filter(Boolean::booleanValue).flatMap(ignored -> tagStore.update(owner, tag).map(rows -> rows == 1))
                .defaultIfEmpty(false));
    }

    private Mono<Boolean> ownedParent(String owner, Integer id) {
        return id == null ? Mono.just(true) : tagStore.existsOwned(owner, id);
    }

    private Mono<Boolean> noCycle(String owner, TagDto tag) {
        if (tag.getFatherId() == null) {
            return Mono.just(true);
        }
        return tagStore.containsDescendant(owner, tag.getId(), tag.getFatherId()).map(descendant -> !descendant);
    }

    @Override
    public Mono<Boolean> reorderTags(String owner, List<TagDto> tags) {
        if (tags.isEmpty()) {
            return Mono.just(false);
        }
        List<Integer> ids = tags.stream().map(TagPo::getId).toList();
        if (ids.contains(null) || new HashSet<>(ids).size() != ids.size()) {
            return Mono.just(false);
        }
        return transactions.required(() -> lockOwner(owner).then(tagStore.countOwned(owner, ids))
                .filter(count -> count == ids.size())
                .flatMap(ignored -> Flux.fromIterable(ids).index()
                        .concatMap(entry -> tagStore.updateOrder(owner, entry.getT2(), Math.toIntExact(entry.getT1() + 1)))
                        .then(Mono.just(true))).defaultIfEmpty(false));
    }

    @Override
    public Mono<Boolean> removeRecursive(String owner, Integer id) {
        if (id == null) {
            return Mono.just(false);
        }
        return transactions.required(() -> lockOwner(owner).then(tagStore.lockDescendants(owner, id).collectList())
                .filter(ids -> !ids.isEmpty())
                .flatMap(ids -> relationStore.deleteByTagIds(ids).then(tagStore.deleteByIds(ids)).map(rows -> rows > 0))
                .defaultIfEmpty(false));
    }

    private Mono<Long> lockOwner(String owner) {
        return tagStore.lockOwner(owner)
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Tag owner unavailable")));
    }
}
