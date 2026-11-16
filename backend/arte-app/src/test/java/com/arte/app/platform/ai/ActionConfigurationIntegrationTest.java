package com.arte.app.platform.ai;

import com.arte.ainew.api.entry.ActionConfigurations.Activate;
import com.arte.ainew.api.entry.ActionConfigurations.Save;
import com.arte.ainew.api.entry.ActionConfigurations.Selection;
import com.arte.ainew.api.entry.ActionPresetDefinition;
import com.arte.ainew.api.entry.ActionMessageTemplate;
import com.arte.ainew.application.entry.ActionConfigurationService;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore;
import com.arte.ainew.spi.auth.ActionConfigurationAccess.Session;
import com.arte.ainew.web.ConversationExceptionHandler;
import com.arte.ainew.web.controller.NewAiActionConfigurationController;
import com.arte.app.platform.persistence.JdbcPublicTransactionRunner;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class ActionConfigurationIntegrationTest {

    private static final Scope SPACE = new Scope("tenant", "space");
    private static final Scope OTHER_SPACE = new Scope("tenant", "other-space");
    private static final DefinitionRef BASE = new DefinitionRef("action", "continue", "2");
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Session ALICE = owner("alice");
    private static final Session BOB = owner("bob");
    private Scheduler scheduler;
    private JdbcDataSource source;
    private ActionConfigurationService service;

    @BeforeEach
    void setup() {
        source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new FileSystemResource("../arte-ai/scripts/arte-ai-action-configuration-migration.sql")).execute(source);
        scheduler = Schedulers.newBoundedElastic(4, 100, "action-config-test");
        service = service();
    }

    @AfterEach
    void cleanup() {
        scheduler.dispose();
        new org.springframework.jdbc.core.JdbcTemplate(source).execute("SHUTDOWN");
    }

    @Test
    void savingKeepsTheOldSelectionAndHistoryCanBeActivatedAndRecovered() {
        var initial = service.detail(ALICE, SPACE, "continue", null).block(WAIT);
        assertEquals("0", initial.configurationVersion());
        assertEquals(Selection.SYSTEM_DEFAULT, initial.active().selection());
        var save = new Save("0", BASE, null, null, Map.of("instruction", NODES.stringNode("语气自然")));
        var first = service.save(ALICE, SPACE, "continue", "save-first", save).block(WAIT);
        assertEquals(Selection.SYSTEM_DEFAULT, first.active().selection());
        assertEquals("1", first.savedRevision().ref().presetRevision());

        var v1 = first.savedRevision().ref();
        var selected = service.activate(ALICE, SPACE, "continue", "select-first", new Activate("1", Selection.PERSONAL, v1)).block(WAIT);
        assertEquals(v1, selected.active().ref());
        var second = service.save(ALICE, SPACE, "continue", "save-second", new Save("2", BASE, v1.presetId(), "1",
                Map.of("instruction", NODES.stringNode("语气简练")))).block(WAIT);
        assertEquals("2", second.savedRevision().ref().presetRevision());
        assertEquals(v1, second.active().ref());
        assertEquals(first, service().save(ALICE, SPACE, "continue", "save-first", save).block(WAIT));
        assertEquals(first, service().receipt(ALICE, SPACE, "continue", "save-first").block(WAIT));
        rejected(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT, service.activate(ALICE, SPACE, "continue", "save-first",
                new Activate("3", Selection.SYSTEM_DEFAULT, null)));

        var reverted = service.activate(ALICE, SPACE, "continue", "use-system", new Activate("3", Selection.SYSTEM_DEFAULT, null)).block(WAIT);
        assertEquals(Selection.SYSTEM_DEFAULT, reverted.active().selection());
        assertEquals(List.of(second.savedRevision(), first.savedRevision()), service.detail(ALICE, SPACE, "continue", null).block(WAIT).history().records());
    }

    @Test
    void concurrentSwitchesAllowOneWinnerAndOtherOwnersCannotReadOrActivateIt() {
        var first = service.save(ALICE, SPACE, "continue", "add", new Save("0", BASE, null, null, Map.of())).block(WAIT);
        var v1 = first.savedRevision().ref();
        var second = service.save(ALICE, SPACE, "continue", "add-next", new Save("1", BASE, v1.presetId(), "1", Map.of())).block(WAIT);
        var v2 = second.savedRevision().ref();

        var attempted = Mono.zip(
                service.activate(ALICE, SPACE, "continue", "activate-a", new Activate("2", Selection.PERSONAL, v1)).materialize(),
                service().activate(ALICE, SPACE, "continue", "activate-b", new Activate("2", Selection.PERSONAL, v2)).materialize()).block(WAIT);
        assertNotEquals(attempted.getT1().isOnNext(), attempted.getT2().isOnNext());
        var lost = attempted.getT1().isOnError() ? attempted.getT1() : attempted.getT2();
        assertEquals(ResultCodeEnum.AI_VERSION_CONFLICT, ((AdmissionException) lost.getThrowable()).getResultCode());
        var active = service.detail(ALICE, SPACE, "continue", null).block(WAIT);
        assertEquals("3", active.configurationVersion());
        assertEquals((attempted.getT1().isOnNext() ? attempted.getT1() : attempted.getT2()).get().active(), active.active());

        assertTrue(service.detail(BOB, SPACE, "continue", null).block(WAIT).history().records().isEmpty());
        assertEquals(Selection.SYSTEM_DEFAULT, service.detail(ALICE, OTHER_SPACE, "continue", null).block(WAIT).active().selection());
        rejected(ResultCodeEnum.AI_NOT_FOUND, service.receipt(BOB, SPACE, "continue", "add"));
        rejected(ResultCodeEnum.AI_NOT_FOUND, service.activate(BOB, SPACE, "continue", "foreign", new Activate("0", Selection.PERSONAL, v1)));
    }

    @Test
    void rejectsInvalidOverridesWithoutAdvancingTheConfiguration() {
        rejected(ResultCodeEnum.AI_INVALID_ACTION_INPUT, service.save(ALICE, SPACE, "continue", "range",
                new Save("0", BASE, null, null, Map.of("minCharacters", NODES.numberNode(800), "maxCharacters", NODES.numberNode(50)))));
        rejected(ResultCodeEnum.AI_INVALID_ACTION_INPUT, service.save(ALICE, SPACE, "continue", "system-message",
                new Save("0", BASE, null, null, Map.of("system", NODES.stringNode("invalid")))));
        assertEquals("0", service.detail(ALICE, SPACE, "continue", null).block(WAIT).configurationVersion());
    }

    @Test
    void configurationHttpUsesStringVersionsAndReturnsOriginalOwnerReceipt() throws Exception {
        MockMvc mvc = standaloneSetup(new NewAiActionConfigurationController(service, authentication -> owner(authentication.getName())))
                .setControllerAdvice(new ConversationExceptionHandler()).build();
        var saved = mvc.perform(request("saveRevision", "alice", """
                {"scope":{"tenantId":"tenant","workspaceId":"space"},"entryId":"continue","expectedVersion":"0",
                 "definitionRef":{"type":"action","id":"continue","version":"2"},"overrides":{"instruction":"语气简练"}}
                """).header("Idempotency-Key", "save-rest")).andReturn();
        mvc.perform(asyncDispatch(saved)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active.selection").value("SYSTEM_DEFAULT"))
                .andExpect(jsonPath("$.data.configurationVersion").isString())
                .andExpect(jsonPath("$.data.savedRevision.ref.presetRevision").value("1"))
                .andExpect(jsonPath("$.data.savedRevision.overrides.instruction").value("语气简练"));
        String receipt = """
                {"scope":{"tenantId":"tenant","workspaceId":"space"},"entryId":"continue","operationKey":"save-rest"}
                """;
        mvc.perform(asyncDispatch(mvc.perform(request("configurationReceipt", "alice", receipt)).andReturn()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.operationKey").value("save-rest"));
        mvc.perform(asyncDispatch(mvc.perform(request("configurationReceipt", "bob", receipt)).andReturn()))
                .andExpect(status().isNotFound());
    }

    @Test
    void upgradedRowsAndCommandsRemainReadableAndTemplateErrorsLocateTheirField() throws Exception {
        var legacy = new Save("0", BASE, null, null, Map.of("instruction", NODES.stringNode("原写作要求")));
        var saved = service.save(ALICE, SPACE, "continue", "old-command", legacy).block(WAIT);
        new org.springframework.jdbc.core.JdbcTemplate(source).execute("ALTER TABLE arte_ai_action_revision DROP COLUMN message_template_json");
        new ResourceDatabasePopulator(new FileSystemResource("../arte-ai/scripts/arte-ai-action-message-template-upgrade-mysql.sql"))
                .execute(source);
        assertEquals(saved, service.save(ALICE, SPACE, "continue", "old-command", legacy).block(WAIT));
        assertNull(service.detail(ALICE, SPACE, "continue", null).block(WAIT).history().records().getFirst().messageTemplate());

        MockMvc mvc = standaloneSetup(new NewAiActionConfigurationController(service, authentication -> owner(authentication.getName())))
                .setControllerAdvice(new ConversationExceptionHandler()).build();
        var detail = mvc.perform(request("getConfiguration", "alice", """
                {"scope":{"tenantId":"tenant","workspaceId":"space"},"entryId":"continue"}
                """)).andReturn();
        mvc.perform(asyncDispatch(detail)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.templateEditor.languageVersion").value("1"));
        String command = """
                {"scope":{"tenantId":"tenant","workspaceId":"space"},"entryId":"continue","expectedVersion":"1",
                 "definitionRef":{"type":"action","id":"continue","version":"2"},"overrides":{},
                 "templateMode":"OVERRIDE","messageTemplate":{"languageVersion":"1","system":"{{@article.target|json@}}"}}
                """;
        mvc.perform(asyncDispatch(mvc.perform(request("validateTemplate", "alice", command.replace("\"templateMode\":\"OVERRIDE\",", "")))
                        .andReturn()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false));
        mvc.perform(asyncDispatch(mvc.perform(request("saveRevision", "alice", command).header("Idempotency-Key", "bad-template"))
                        .andReturn()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.issues[0].field").value("messageTemplate.system"))
                .andExpect(jsonPath("$.data.issues[0].code").value("WRONG_ROLE"));
    }

    private static MockHttpServletRequestBuilder request(String path, String subject, String content) {
        return post("/ai-new/action/" + path).contentType("application/json").content(content)
                .principal(UsernamePasswordAuthenticationToken.authenticated(subject, null, List.of()));
    }

    private ActionConfigurationService service() {
        var integer = ActionPresetDefinition.Kind.INTEGER;
        var roles = java.util.Set.of(ActionMessageTemplate.Role.USER);
        var editor = new ActionMessageTemplate.Editor(new ActionMessageTemplate.Messages("续写", "{{@article.target|json@}}"),
                "只输出正文 JSON", List.of(new ActionMessageTemplate.Variable("article.target", "原文", "固定原文", "Material",
                roles, ActionMessageTemplate.Encoding.JSON, ActionMessageTemplate.RequiredWhen.ALWAYS, null, 1)));
        var definition = new ActionPresetDefinition(BASE, "续写", Map.of(
                "minCharacters", new ActionPresetDefinition.Field("最少字数", integer, NODES.numberNode(300), 1, 800),
                "maxCharacters", new ActionPresetDefinition.Field("最多字数", integer, NODES.numberNode(500), 1, 800),
                "instruction", new ActionPresetDefinition.Field("个人写作要求", ActionPresetDefinition.Kind.TEXT, NODES.stringNode(""), 0, 4096)),
                List.of(new ActionPresetDefinition.Range("minCharacters", "maxCharacters")), editor);
        return new ActionConfigurationService(List.of(definition), new JdbcActionConfigurationStore(source),
                new JdbcPublicTransactionRunner(source, new DataSourceTransactionManager(source), 10), scheduler);
    }

    private static Session owner(String subject) {
        return new Session() {
            @Override
            public <T> T inCurrentTransaction(Scope scope, Function<ExecutionOwner, T> operation) {
                return operation.apply(new ExecutionOwner(scope.tenantId(), scope.workspaceId(), subject));
            }
        };
    }

    private static void rejected(ResultCodeEnum code, Mono<?> operation) {
        assertEquals(code, assertThrows(AdmissionException.class, () -> operation.block(WAIT)).getResultCode());
    }
}
