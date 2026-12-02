package com.arte.app.service.base;

import com.arte.app.api.base.TagRelationService;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagRelationDto;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * <p>
 * 标签关系表 服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-12-20
 */
@Service
public class TagRelationServiceImpl implements TagRelationService {
    private final PublicTransactionRunner transactions;
    private final R2dbcPrivateTagRelationStore relationStore;

    public TagRelationServiceImpl(DatabaseClient databaseClient, PublicTransactionRunner transactions) {
        this.transactions = transactions;
        this.relationStore = new R2dbcPrivateTagRelationStore(databaseClient);
    }

    @Override
    public Mono<Boolean> addRelation(String owner, TagRelationDto param) {
        String type = param.getTagType().getValue();
        Mono<String> existing = relationStore.lockRelationType(param.getTagId(), param.getSourceId());
        return transactions.required(() -> relationStore.lockOwnedTag(owner, param.getTagId())
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Tag unavailable")))
                .then(existing).flatMap(savedType -> type.equals(savedType) ? Mono.just(false)
                        : Mono.error(new DuplicateKeyException("Source and tag are already bound")))
                .switchIfEmpty(Mono.defer(() -> relationStore.insert(type, param.getTagId(), param.getSourceId())
                        .filter(count -> count == 1).switchIfEmpty(Mono.error(
                                () -> new IllegalStateException("Tag relation was not inserted"))).thenReturn(true))));
    }

    @Override
    public Mono<Boolean> deleteRelation(String owner, TagRelationDto param) {
        return transactions.required(() -> relationStore.deleteScoped(owner, param).map(rows -> rows > 0));
    }

    @Override
    public Mono<List<TagDto>> relatedTags(String owner, TagRelationDto param) {
        return relationStore.findScoped(owner, param).collectList();
    }
}
