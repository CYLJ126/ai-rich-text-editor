package com.arte.app.platform.ai;

import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.release.StaticToolPublicationValidator;
import com.arte.ai.application.tool.release.ToolReleaseService;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.tool.ToolRelease;
import com.arte.ai.pojo.tool.ToolReleaseCommand;
import com.arte.ai.pojo.tool.ToolReleaseReceipt;
import com.arte.ai.spi.persistence.ToolReleaseStore;
import com.arte.ai.web.ToolManagementValues;
import com.arte.ai.web.request.ToolManagementRequests.Review;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/**
 * 新库默认工具发布。
 * <p>
 * 本地工具发现完成后，从数据库读取初始化清单，预检其中已发现且仍处于草稿状态的固定版本。
 * 待发布版本全部通过预检后，由系统服务身份提交发布并记录审计回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/07 ✾
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class DefaultToolPublication implements SmartLifecycle {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Principal INITIALIZER = new Principal("arte-tool-bootstrap", PrincipalKindEnum.SERVICE, PrincipalStatusEnum.ACTIVE);

    private final DatabaseClient database;
    private final StaticToolDiscovery discovery;
    private final ToolReleaseStore releases;
    private final StaticToolPublicationValidator validator;
    private final ToolReleaseService releaseService;
    private final Clock clock;
    private volatile boolean running;

    DefaultToolPublication(DatabaseClient database, StaticToolDiscovery discovery, ToolReleaseStore releases,
                           StaticToolPublicationValidator validator, ToolReleaseService releaseService,
                           @Qualifier("aiClock") Clock clock) {
        this.database = database;
        this.discovery = discovery;
        this.releases = releases;
        this.validator = validator;
        this.releaseService = releaseService;
        this.clock = clock;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        try {
            initialize().block(Duration.ofSeconds(30));
        } catch (RuntimeException failure) {
            log.warn("AI_TOOL_DEFAULT_PUBLICATION_INCOMPLETE type={}", failure.getClass().getSimpleName());
        }
        running = true;
    }

    Mono<Void> initialize() {
        StaticToolDiscovery.State state = discovery.state();
        if (!state.discoveryHealthy()) {
            return Mono.empty();
        }

        return database.sql("""
                        SELECT 1 FROM information_schema.tables
                        WHERE table_schema = SCHEMA() AND table_name = 'arte_ai_tool_publication_seed'
                        """).map((row, metadata) -> true).one()
                .flatMapMany(exists -> database.sql("""
                        SELECT tool_id, tool_version, review FROM arte_ai_tool_publication_seed
                        ORDER BY tool_id, tool_version
                        """).map((row, metadata) -> new Seed(new DefinitionRef("tool", row.get("tool_id", String.class),
                        row.get("tool_version", String.class)), row.get("review", String.class))).all())
                .filter(seed -> state.snapshot().tools().containsKey(seed.tool()))
                .concatMap(seed -> releases.find(seed.tool()).filter(release -> release.state() == ToolRelease.State.DRAFT)
                        .map(release -> new ToolReleaseCommand(seed.tool(), ToolReleaseCommand.Action.PUBLISH, release.version(),
                                UUID.randomUUID().toString(), "初始化部署默认工具",
                                ToolManagementValues.review(JSON.readValue(seed.review(), Review.class)), null))
                        .flatMap(command -> validator.validate(command.tool(), command.review()).map(validation -> {
                            if (!validation.valid()) {
                                log.warn("AI_TOOL_DEFAULT_PUBLICATION_PRECHECK_REJECTED tool={} issues={}", command.tool(), validation.issues());
                                throw new IllegalStateException("Default tool publication precheck failed");
                            }
                            return command;
                        })))
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(this::publish)
                .then();
    }

    private Mono<Void> publish(ToolReleaseCommand command) {
        TrustedActor actor = new TrustedActor(INITIALIZER, clock.instant());
        return releaseService.execute(actor, command).flatMap(outcome -> {
            ToolReleaseReceipt receipt = outcome.value();
            if (receipt != null && receipt.outcome() == StoreOutcome.Code.APPLIED) {
                return Mono.empty();
            }
            String code = receipt == null ? outcome.code().name() : receipt.rejection().name();
            return releases.find(command.tool()).filter(release -> release.state() != ToolRelease.State.DRAFT)
                    .switchIfEmpty(Mono.defer(() -> {
                        log.warn("AI_TOOL_DEFAULT_PUBLICATION_REJECTED tool={} code={}", command.tool(), code);
                        return Mono.error(new IllegalStateException("Default tool publication was rejected"));
                    })).then();
        });
    }

    @Override
    public synchronized void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 1;
    }

    private record Seed(DefinitionRef tool, String review) {
    }
}
