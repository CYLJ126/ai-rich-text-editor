package com.arte.ai.tool.discovery;

import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.application.tool.schema.ToolSchemaValidator;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.tool.ToolDefinitionRevision;
import com.arte.ai.spi.adapter.StaticToolDefinitionSource;
import com.arte.app.platform.ai.R2dbcToolCatalogStore;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.arte.ai.application.tool.discovery.StaticToolDiscovery.Code.*;
import static com.arte.ai.tool.discovery.LocalToolFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 临时 H2 的真实 R2DBC 事务验证；不连接配置中的业务数据库。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 09:30
 */
public class StaticToolDiscoveryPersistenceTest {
    private static final Duration WAIT = Duration.ofSeconds(15);
    private Scheduler scheduler;
    private DatabaseClient db;
    private R2dbcToolCatalogStore store;

    @BeforeEach
    public void setup() {
        var connections = AiR2dbcTestDatabase.h2("mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-ddl-mysql.sql")).populate(connections).block(WAIT);
        scheduler = Schedulers.newBoundedElastic(2, 16, "tool-discovery-sql-test");
        var database = AiR2dbcTestDatabase.connect(connections);
        db = database.client();
        store = new R2dbcToolCatalogStore(database.client(), database.transactions(), new JacksonExecutionRecordCodec(), Clock.systemUTC());
    }

    @AfterEach
    public void cleanup() {
        scheduler.dispose();
        db.sql("DROP ALL OBJECTS").then().block(WAIT);
    }

    private StaticToolDiscovery service(StaticToolRegistry.Registration... registrations) {
        return new StaticToolDiscovery(new StaticToolRegistry(List.of(registrations)), store, new ToolSchemaValidator(), scheduler, Clock.systemUTC(), Duration.ofSeconds(2));
    }

    @Test
    public void twoNodesShareImmutableHistoryAndProduceTheSameContentManifest() {
        var fixture = fixture("text", "v1");
        var one = service(fixture.registration());
        var two = service(fixture.registration());
        assertEquals(APPLIED, one.refresh().block(WAIT).code());
        assertEquals(REPLAYED, two.refresh().block(WAIT).code());
        assertEquals(one.state().snapshot().checksum(), two.state().snapshot().checksum());
        assertEquals(fixture.revision(), store.findTool(fixture.revision().tool().definition()).block(WAIT));
        assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_definition").mapValue(Long.class).one().block(WAIT));
    }

    @Test
    public void restartedNodeCannotInstallDriftEvenWhenAnotherProviderIsNew() {
        var original = fixture("text", "v1");
        service(original.registration()).refresh().block(WAIT);
        var changed = new ToolDefinitionRevision(withTitle(original.revision().tool(), "Changed"), original.provider().definition(), original.revision().target());
        var newProvider = fixture("other", "v1");
        var restarted = service(original.registration(() -> Mono.just(new StaticToolDefinitionSource.Definitions(List.of(original.schema()), List.of(changed)))), newProvider.registration());
        assertEquals(CONTRACT_DRIFT, restarted.refresh().block(WAIT).code());
        assertNull(restarted.state().snapshot());
        assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_provider").mapValue(Long.class).one().block(WAIT));
        assertNull(store.findProvider(newProvider.provider().definition()).block(WAIT));
        assertEquals(original.revision(), store.findTool(original.revision().tool().definition()).block(WAIT));
    }

    @Test
    public void sqlFailureRollsBackNewArtifactsAndKeepsThePreviousNodeView() {
        var original = fixture("text", "v1");
        var definitions = new AtomicReference<>(original.definitions());
        var discovery = service(original.registration(() -> Mono.just(definitions.get())));
        discovery.refresh().block(WAIT);
        var previous = discovery.state().snapshot();
        var extraSchema = schema(ref("schema", "extra", "v1"), original.schema().document());
        definitions.set(new StaticToolDefinitionSource.Definitions(List.of(original.schema(), extraSchema), List.of(original.revision())));
        db.sql("ALTER TABLE arte_ai_tool_schema ADD CONSTRAINT injected_failure CHECK (id_key <> '" +
                com.arte.ai.serialization.CanonicalJson.key("schema", "extra", "v1") + "')").then().block(WAIT);
        assertEquals(STORE_FAILED, discovery.refresh().block(WAIT).code());
        assertSame(previous, discovery.state().snapshot());
        assertFalse(discovery.state().discoveryHealthy());
        assertNull(store.findSchema(extraSchema.definition()).block(WAIT));
        db.sql("ALTER TABLE arte_ai_tool_schema DROP CONSTRAINT injected_failure").then().block(WAIT);
        assertEquals(APPLIED, discovery.refresh().block(WAIT).code());
        assertNotNull(store.findSchema(extraSchema.definition()).block(WAIT));
    }
}
