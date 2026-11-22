package com.arte.app.web.controller.platform;

import com.arte.app.platform.article.R2dbcArticleTagBindings;
import com.arte.app.platform.tag.R2dbcResourceTagQueries;
import com.arte.app.platform.tag.R2dbcResourceTagCommands;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.tag.ResourceTags.*;
import com.arte.core.utils.platform.PlatformChecks;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.web.server.ServerWebExchange;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 工作空间标签目录与资源绑定的公共 HTTP 入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
@RestController
@RequestMapping("/tags")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.platform", name = {"identity.enabled", "persistence.enabled",
        "workspace.enabled"}, havingValue = "true")
public class ResourceTagController {

    private final R2dbcResourceTagQueries queries;
    private final R2dbcResourceTagCommands commands;
    private final R2dbcArticleTagBindings articleTags;

    public ResourceTagController(R2dbcResourceTagQueries queries, R2dbcResourceTagCommands commands, R2dbcArticleTagBindings articleTags) {
        this.queries = queries;
        this.commands = commands;
        this.articleTags = articleTags;
    }

    @PostMapping("/tree/list")
    public Mono<ResultContext<PageResult<Node>>> list(Authentication auth, @Valid @RequestBody TreeList request) {
        return queries.list(auth, request.scope(), request.parentId(), page(request.page())).map(ResultContext::success);
    }

    @PostMapping("/tree/search")
    public Mono<ResultContext<PageResult<Node>>> search(Authentication auth, @Valid @RequestBody TreeSearch request) {
        return queries.search(auth, request.scope(), request.term(), Boolean.TRUE.equals(request.includeArchived()), page(request.page()))
                .map(ResultContext::success);
    }

    @PostMapping("/tree/get")
    public Mono<ResultContext<Node>> get(Authentication auth, @Valid @RequestBody TagRequest request) {
        return queries.get(auth, request.scope(), request.tagId()).map(ResultContext::success);
    }

    @PostMapping("/tree/listArchived")
    public Mono<ResultContext<PageResult<Node>>> archived(Authentication auth, @Valid @RequestBody ArchivedSearch request) {
        return queries.listArchived(auth, request.scope(), request.term(), page(request.page())).map(ResultContext::success);
    }

    @PostMapping("/tree/create")
    public Mono<ResultContext<CommandReceipt<Node>>> create(Authentication auth, @Valid @RequestBody Create request,
                                                            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http) {
        var meta = meta(key, http);
        return commands.create(auth, request.scope(), request.parentId(), request.name(), meta).map(ResultContext::success);
    }

    @PostMapping("/tree/rename")
    public Mono<ResultContext<CommandReceipt<Node>>> rename(Authentication auth, @Valid @RequestBody Rename request,
                                                            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http) {
        var meta = meta(key, http);
        return commands.rename(auth, request.scope(), request.tagId(), request.name(), request.expectedVersion(), meta).map(ResultContext::success);
    }

    @PostMapping("/tree/move")
    public Mono<ResultContext<CommandReceipt<Node>>> move(Authentication auth, @Valid @RequestBody MoveRequest request,
                                                          @RequestHeader("Idempotency-Key") String key, ServerWebExchange http) {
        var meta = meta(key, http);
        var command = new Move(request.tagId(), request.expectedVersion(), request.targetParentId(),
                request.placement(), request.siblingId(), request.expectedSiblingVersion());
        return commands.move(auth, request.scope(), command, meta).map(ResultContext::success);
    }

    @PostMapping("/tree/archive")
    public Mono<ResultContext<CommandReceipt<Node>>> archive(Authentication auth, @Valid @RequestBody Archive request,
                                                             @RequestHeader("Idempotency-Key") String key, ServerWebExchange http) {
        var meta = meta(key, http);
        return commands.archive(auth, request.scope(), request.tagId(), request.expectedVersion(), meta).map(ResultContext::success);
    }

    @PostMapping("/tree/restore")
    public Mono<ResultContext<CommandReceipt<Node>>> restore(Authentication auth, @Valid @RequestBody Restore request,
                                                             @RequestHeader("Idempotency-Key") String key, ServerWebExchange http) {
        var meta = meta(key, http);
        return commands.restore(auth, request.scope(), request.tagId(), request.targetParentId(), request.expectedVersion(), meta)
                .map(ResultContext::success);
    }

    @PostMapping("/bindings/get")
    public Mono<ResultContext<Bindings>> bindings(Authentication auth, @RequestBody Target target) {
        return articleTags.get(auth, target).map(ResultContext::success);
    }

    @PostMapping("/bindings/set")
    public Mono<ResultContext<CommandReceipt<Bindings>>> bind(Authentication auth, @Valid @RequestBody Bind request,
                                                              @RequestHeader("Idempotency-Key") String key, ServerWebExchange http) {
        var meta = meta(key, http);
        var target = new Target(request.scope(), request.resource());
        return articleTags.set(auth, target, request.tagIds(), request.expectedResourceVersion(), meta).map(ResultContext::success);
    }

    @PostMapping("/bindings/listResources")
    public Mono<ResultContext<PageResult<ResourceRef>>> resources(Authentication auth, @Valid @RequestBody ResourceList request) {
        return articleTags.resources(auth, request.scope(), request.tagId(), request.resourceType(), page(request.page())).map(ResultContext::success);
    }

    private static PageQuery page(PageQuery value) {
        return value == null ? new PageQuery(1, 20) : value;
    }

    private static CommandMeta meta(String key, ServerWebExchange http) {
        PlatformChecks.id(key, "Idempotency-Key");
        return new CommandMeta(key, PlatformHttpContext.traceId(http));
    }

    public record TreeList(@NotNull Scope scope, String parentId, PageQuery page) {
    }

    public record TreeSearch(@NotNull Scope scope, String term, Boolean includeArchived, PageQuery page) {
    }

    public record ArchivedSearch(@NotNull Scope scope, String term, PageQuery page) {
    }

    public record TagRequest(@NotNull Scope scope, @NotNull String tagId) {
    }

    public record Create(@NotNull Scope scope, @NotNull String name, String parentId) {
    }

    public record Rename(@NotNull Scope scope, @NotNull String tagId, @NotNull String name,
                         @NotNull Long expectedVersion) {
    }

    public record MoveRequest(@NotNull Scope scope, @NotNull String tagId, @NotNull Long expectedVersion,
                              String targetParentId,
                              @NotNull Placement placement, String siblingId, Long expectedSiblingVersion) {
    }

    public record Archive(@NotNull Scope scope, @NotNull String tagId, @NotNull Long expectedVersion) {
    }

    public record Restore(@NotNull Scope scope, @NotNull String tagId, @NotNull Long expectedVersion,
                          @JsonProperty(value = "targetParentId", required = true) String targetParentId) {
    }

    public record Bind(@NotNull Scope scope, @NotNull ResourceRef resource, @NotNull List<String> tagIds,
                       @NotNull Long expectedResourceVersion) {
    }

    public record ResourceList(@NotNull Scope scope, @NotNull String tagId, ResourceType resourceType, PageQuery page) {
    }
}
