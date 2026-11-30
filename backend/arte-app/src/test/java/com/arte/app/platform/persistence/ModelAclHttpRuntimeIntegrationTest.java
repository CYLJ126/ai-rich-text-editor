package com.arte.app.platform.persistence;

import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.app.platform.ai.AiControlData;
import com.arte.app.web.controller.platform.ModelResourceController;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableReactiveMethodSecurity;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ModelAclHttpRuntimeIntegrationTest {
    private static final String MODEL = "/ai/model-resource/";
    private static final DefinitionRef BARE_BINDING = new DefinitionRef("binding", "text", "v1");

    @Test
    void bareCatalogBindingCannotCreateAModelVersionOrActivateAnAclManifest() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            R2dbcModelTestFixture.install(fixture);
            fixture.installDdl("../arte-ai/scripts/arte-ai-ddl-mysql.sql");
            fixture.installSchema(AppSchemaSql.AI_CONTROL);
            var owner = fixture.alice();
            var scope = fixture.initialize(owner).value().workspace().scope();
            seedBareCatalog(fixture, fixture.actor(owner).principal().subjectId());

            R2dbcModelTestFixture.enabled(fixture).withUserConfiguration(MethodSecurity.class).run(c -> {
                assertNull(c.getStartupFailure());
                try (var http = new ManagementHttpHarness(c.getBean(ModelResourceController.class))) {
                    String created = fixture.json.write(Map.of("scope", scope, "name", "HTTP database model", "modelKind", "PERSONAL"));
                    String resourceId = http.ok(MODEL + "createModelResource", created, "http-create", owner)
                            .getJSONObject("data").getJSONObject("value").getStr("resourceId");
                    http.rejected(MODEL + "associateModelResourceVersion", fixture.json.write(Map.of("scope", scope, "resourceId", resourceId,
                                    "expectedVersion", 0, "binding", BARE_BINDING, "source", "DATABASE", "catalogRevision", 1)),
                            "bare-adopt", owner, 409, "CAPABILITY_NOT_ENABLED");
                    http.rejected(MODEL + "associateModelResourceVersion", fixture.json.write(Map.of("scope", scope, "resourceId", resourceId,
                                    "expectedVersion", 0, "binding", BARE_BINDING, "source", "FIXED")),
                            "fixed-adopt", owner, 409, "CAPABILITY_NOT_ENABLED");
                    http.rejected(MODEL + "updateModelAclScope", fixture.json.write(Map.of("scope", scope, "expectedVersion", 0, "source", "DATABASE",
                            "bindings", List.of(BARE_BINDING))), "bare-migrate", owner, 409, "CAPABILITY_NOT_ENABLED");
                    for (String table : List.of("arte_ai_model_version", "arte_ai_model_acl_scope", "arte_ai_invocation")) {
                        assertEquals(0L, fixture.database.scalar("SELECT COUNT(*) FROM " + table, Long.class), table);
                    }
                    assertEquals(0L, fixture.database.scalar("""
                            SELECT COUNT(*) FROM arte_platform_command WHERE operation_key IN ('bare-adopt','fixed-adopt','bare-migrate')
                            """, Long.class));
                }
            });
        }
    }

    @Test
    void methodSecurityAndTrustedSessionRejectAnonymousOrNameOnlyPrincipals() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            var scope = fixture.initialize(fixture.alice()).value().workspace().scope();
            R2dbcModelTestFixture.enabled(fixture).withUserConfiguration(MethodSecurity.class).run(c -> {
                assertNull(c.getStartupFailure());
                try (var http = new ManagementHttpHarness(c.getBean(ModelResourceController.class))) {
                    String body = fixture.json.write(Map.of("scope", scope));
                    http.rejected(MODEL + "getModelAclScope", body, null, null, 403, "ACCESS_DENIED");
                    var nameOnly = UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of());
                    http.rejected(MODEL + "getModelAclScope", body, null, nameOnly, 401, "UNAUTHENTICATED");
                }
            });
        }
    }

    private static void seedBareCatalog(R2dbcPlatformTestFixture fixture, String subject) {
        var capability = new CapabilityDescriptor(new DefinitionRef("capability", "text", "v1"), CapabilityDescriptor.Kind.GENERATION,
                ControlDefinitionChecks.INPUT_SCHEMA, ControlDefinitionChecks.OUTPUT_SCHEMA,
                Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING),
                CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
        var price = new Money(BigDecimal.ONE, Currency.getInstance("CNY"));
        var rate = new ControlConfiguration.Rate(new DefinitionRef("rate", "text-price", "v1"), price, price);
        var connection = new ConnectionDefinition(new DefinitionRef("connection", "deepseek", "v1"), "deepseek",
                new DefinitionRef("protocol", "chat-completions-sse", "v1"), URI.create("https://model.example.test/v1"), null,
                ConnectionDefinition.State.ENABLED, Duration.ofSeconds(10), Duration.ofSeconds(120), 1000000);
        var bare = new ResolvedBinding(BARE_BINDING, capability, connection.definition(), "deepseek-chat", 65536L, rate.definition());
        var catalog = new AiControlData.Catalog(List.of(capability), List.of(bare), List.of(connection), List.of(rate), List.of(), List.of(),
                new AiControlData.Preset(false, List.of(), List.of()));
        fixture.database.execute("""
                INSERT INTO arte_ai_control_revision (version, payload, published_by, published_at) VALUES (1, ?, ?, CURRENT_TIMESTAMP)
                """, fixture.json.write(catalog), subject);
        fixture.database.execute("UPDATE arte_ai_control_head SET version=1 WHERE id=1");
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableReactiveMethodSecurity(proxyTargetClass = true)
    static class MethodSecurity {
    }
}
