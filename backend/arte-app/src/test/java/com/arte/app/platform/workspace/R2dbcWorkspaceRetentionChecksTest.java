package com.arte.app.platform.workspace;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.tool.ToolChatBudget;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.pojo.tool.ToolInvocation;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.spi.workspace.WorkspaceClosureInspector.Inspection;
import io.r2dbc.h2.H2ConnectionConfiguration;
import io.r2dbc.h2.H2ConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.r2dbc.core.DatabaseClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用真实快照编码验证未知执行和资金预留，不对账、不篡改 owner。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/10 18:40 ✾
 */
class R2dbcWorkspaceRetentionChecksTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private final JacksonExecutionRecordCodec codec = new JacksonExecutionRecordCodec();
    private final Scope scope = new Scope("tenant", "space");
    private final Instant at = Instant.parse("2026-11-10T00:00:00Z");
    private DatabaseClient db;

    @BeforeEach
    void setup() {
        db = newDatabase();
        for (String table : List.of("arte_ai_invocation", "arte_ai_account", "arte_ai_reservation")) {
            execute("CREATE TABLE " + table + "(id_key VARCHAR(64) PRIMARY KEY, workspace_snapshot VARCHAR)");
        }
    }

    private static DatabaseClient newDatabase() {
        String name = "retention_" + UUID.randomUUID().toString().replace("-", "");
        String url = "mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var bare = DatabaseClient.create(new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url(url).username("sa").build()));
        bare.sql("CREATE SCHEMA " + name).then().block(WAIT);
        return DatabaseClient.create(new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url(url + ";SCHEMA=" + name).username("sa").build()));
    }

    @AfterEach
    void close() {
        execute("DROP ALL OBJECTS");
    }

    private void execute(String sql) {
        db.sql(sql).then().block(WAIT);
    }

    private void write(String table, String id, Object value) {
        db.sql("MERGE INTO " + table + " KEY(id_key) VALUES (:id, :snapshot)")
                .bind("id", id).bind("snapshot", codec.encode(value)).then().block(WAIT);
    }

    private Inspection inspect(DatabaseClient database) {
        return new R2dbcWorkspaceRetentionChecks(database, new PlatformJson(),
                new MockEnvironment().withProperty("arte.ai.enabled", "true"), List.of())
                .inspect(scope).block(WAIT).get("ai");
    }

    private Money money(String value) {
        return new Money(new BigDecimal(value), Currency.getInstance("CNY"));
    }

    private Invocation invocation(String workspace, Invocation.State state) {
        var auth = new ExecutionAuthorization(new ExecutionPrincipal("user", "user", ExecutionPrincipal.Kind.USER), "tenant", workspace, Set.of("ai:invoke"), "grant");
        var context = new ExecutionContext("invocation", "trace", auth, at.plusSeconds(90), null, null, "release", "key");
        var input = new ToolInvocation("call", new DefinitionRef("tool", "local.count", "v1"), new StructuredValue.ObjectValue(Map.of()));
        var request = new InvocationRequest<>(new DefinitionRef("capability", "tool", "v1"), new DefinitionRef("binding", "tool", "v1"),
                input.kind(), input, new ExecutionOptions(context.deadline(), 1, 1000, 0, 0), context);
        var error = state == Invocation.State.UNKNOWN ? new ExecutionError("UNKNOWN", ExecutionError.Phase.INVOCATION, false,
                ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, "trace") : null;
        return new Invocation(request, "a".repeat(64), null, null, null, state, 0, null, null, error, at, at);
    }

    @Test
    void unknownIsNeverTreatedAsFinishedAndOtherScopesDoNotLeak() {
        write("arte_ai_invocation", "i", invocation("space", Invocation.State.UNKNOWN));
        assertTrue(inspect(db).blockers().stream().anyMatch(b -> b.code().equals("EXECUTION_UNKNOWN")));
        write("arte_ai_invocation", "i", invocation("space", Invocation.State.CANCELLED));
        assertTrue(inspect(db).blockers().isEmpty());
        write("arte_ai_invocation", "other", invocation("other", Invocation.State.UNKNOWN));
        assertTrue(inspect(db).blockers().isEmpty());
        assertEquals(Long.valueOf(1), inspect(db).retainedResources().get("invocations"));
    }

    @Test
    void bothAccountHeldAndReservationMustConvergeAndHistoryRemains() {
        var owner = new ExecutionOwner("tenant", "space", "user");
        var rate = new DefinitionRef("rate", "rate", "v1");
        write("arte_ai_account", "a", new BudgetCommands.Account("budget", owner, money("10"), money("2"), money("1"), rate, 0));
        write("arte_ai_reservation", "r", new BudgetReservation("reservation", "budget", "i", "attempt", money("2"), rate,
                BudgetReservation.State.PENDING_RECONCILIATION, 0, at, at.plusSeconds(1)));
        assertEquals(2, inspect(db).blockers().size());
        write("arte_ai_reservation", "r", new BudgetReservation("reservation", "budget", "i", "attempt", money("2"), rate,
                BudgetReservation.State.SETTLED, 1, at, at.plusSeconds(1)));
        assertTrue(inspect(db).blockers().stream().anyMatch(b -> b.code().equals("BUDGET_HELD")));
        write("arte_ai_account", "a", new BudgetCommands.Account("budget", owner, money("10"), money("0"), money("3"), rate, 1));
        assertTrue(inspect(db).blockers().isEmpty());
        assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_ai_reservation").mapValue(Long.class).one().block(WAIT));
    }

    @Test
    void missingRuntimeSchemaOnEitherDatabaseBlocksRatherThanPretendsEmpty() {
        execute("DROP TABLE arte_ai_reservation");
        var unavailable = new ClosureBlocker("ai", "retention", "AI_SCHEMA_UNAVAILABLE", true);
        assertEquals(List.of(unavailable), inspect(db).blockers());
        var separate = newDatabase();
        try {
            assertEquals(List.of(unavailable), inspect(separate).blockers());
        } finally {
            separate.sql("DROP ALL OBJECTS").then().block(WAIT);
        }
    }

    @Test
    void missingArticleStorageBlocksClosureWhenWritingIsEnabled() {
        var retention = new R2dbcWorkspaceRetentionChecks(db, new PlatformJson(),
                new MockEnvironment().withProperty("arte.article.writing.enabled", "true"), List.of());
        var article = retention.inspect(scope).block(WAIT).get("article");
        assertEquals(List.of(new ClosureBlocker("article", "retention", "ARTICLE_AUTHORITY_UNAVAILABLE", false)), article.blockers());
        assertTrue(article.retainedResources().isEmpty());
    }

    @Test
    void toolRunAndBudgetChecksumsMustBeVerifiedBeforeClosure() {
        execute("CREATE TABLE arte_ai_tool_chat_run(state_snapshot VARCHAR,state_digest VARCHAR(64))");
        execute("CREATE TABLE arte_ai_tool_chat_budget(snapshot VARCHAR,digest VARCHAR(64))");
        var run = new ToolChatRun("run", new ExecutionOwner("tenant", "space", "user"), ToolChatRun.State.CANCELLED, 0,
                new ToolChatRun.Checkpoint(0, ToolChatRun.Phase.FINISHED, List.of()), 0, 0, null, null, at, at);
        String state = codec.encode(run), budget = codec.encode(new ToolChatBudget("run", money("10"), money("0"), money("0"), false, 0));
        db.sql("INSERT INTO arte_ai_tool_chat_run VALUES (:payload, :digest)")
                .bind("payload", state).bind("digest", CanonicalJson.sha256(state)).then().block(WAIT);
        db.sql("INSERT INTO arte_ai_tool_chat_budget VALUES (:payload, :digest)")
                .bind("payload", budget).bind("digest", CanonicalJson.sha256(budget)).then().block(WAIT);
        assertTrue(inspect(db).blockers().isEmpty());
        db.sql("UPDATE arte_ai_tool_chat_run SET state_digest = :digest").bind("digest", "0".repeat(64)).then().block(WAIT);
        assertEquals(List.of(new ClosureBlocker("ai", "retention", "AUTHORITY_UNAVAILABLE", true)), inspect(db).blockers());
        db.sql("UPDATE arte_ai_tool_chat_run SET state_digest = :digest").bind("digest", CanonicalJson.sha256(state)).then().block(WAIT);
        db.sql("UPDATE arte_ai_tool_chat_budget SET digest = :digest").bind("digest", "0".repeat(64)).then().block(WAIT);
        assertEquals(List.of(new ClosureBlocker("ai", "retention", "AUTHORITY_UNAVAILABLE", true)), inspect(db).blockers());
    }
}
