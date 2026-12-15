package com.arte.app.platform.ai;

import com.arte.ai.pojo.automation.Automation.Run;
import com.arte.ai.pojo.automation.WritingSkill;
import com.arte.ai.pojo.automation.WritingSkill.Draft;
import com.arte.ai.pojo.automation.WritingSkill.State;
import com.arte.ai.pojo.automation.WritingSkill.Version;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.AutomationStateStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

/**
 * 使用应用的 R2DBC 事务保存 Skill 版本和自动化任务检查点。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 10:32 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.ai.automation.enabled"}, havingValue = "true")
public final class R2dbcAutomationStateStore implements AutomationStateStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SKILL_COLUMNS = "version_no, state, definition, trial_run_id, updated_at";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;

    public R2dbcAutomationStateStore(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    @Override
    public <T> Mono<T> required(Supplier<Mono<T>> work) {
        return transactions.required(work);
    }

    @Override
    public Mono<Version> skill(ExecutionOwner owner, DefinitionRef reference, boolean lock) {
        var query = skillSql(owner, reference, "SELECT " + SKILL_COLUMNS + """
                 FROM arte_ai_skill_version WHERE owner_key = :owner AND skill_key = :skill AND version_no = :version
                """ + (lock ? " FOR UPDATE" : ""));
        return (lock ? transactions.requireWritable() : Mono.<Void>empty())
                .then(query.map((row, metadata) -> skillRecord(row)).one())
                .publishOn(Schedulers.boundedElastic()).map(R2dbcAutomationStateStore::decodeSkill);
    }

    @Override
    public Mono<List<Version>> skills(ExecutionOwner owner) {
        return database.sql("SELECT " + SKILL_COLUMNS + """
                 FROM arte_ai_skill_version WHERE owner_key = :owner ORDER BY updated_at DESC, skill_key, version_no DESC LIMIT 100
                """).bind("owner", ownerKey(owner)).map((row, metadata) -> skillRecord(row)).all()
                .publishOn(Schedulers.boundedElastic()).map(R2dbcAutomationStateStore::decodeSkill).collectList();
    }

    @Override
    public Mono<Long> lastVersion(ExecutionOwner owner, String id) {
        return database.sql("""
                SELECT version_no FROM arte_ai_skill_version
                WHERE owner_key = :owner AND skill_key = :skill
                ORDER BY version_no DESC LIMIT 1
                """).bind("owner", ownerKey(owner)).bind("skill", skillKey(owner, id)).mapValue(Long.class).one().defaultIfEmpty(0L);
    }

    @Override
    public Mono<Boolean> insertSkill(ExecutionOwner owner, Version version) {
        return encode(version.draft()).flatMap(definition -> change(skillSql(owner, version.reference(), """
                INSERT INTO arte_ai_skill_version (owner_key, skill_key, version_no, state, definition, trial_run_id, updated_at)
                VALUES (:owner, :skill, :version, :state, :definition, :trial, :at)
                """).bind("definition", definition), version))
                .onErrorReturn(DuplicateKeyException.class, false);
    }

    @Override
    public Mono<Boolean> changeSkill(ExecutionOwner owner, Version version, State expected) {
        return change(skillSql(owner, version.reference(), """
                UPDATE arte_ai_skill_version SET state = :state, trial_run_id = :trial, updated_at = :at
                WHERE owner_key = :owner AND skill_key = :skill AND version_no = :version AND state = :expected
                """).bind("expected", expected.name()), version);
    }

    private Mono<Boolean> change(DatabaseClient.GenericExecuteSpec query, Version version) {
        var parameters = query.bind("state", version.state().name()).bind("at", utc(version.updatedAt()));
        return rowsChanged(version.trialRunId() == null ? parameters.bindNull("trial", String.class) : parameters.bind("trial", version.trialRunId()));
    }

    @Override
    public Mono<Run> run(ExecutionOwner owner, String id) {
        return runSql(owner, id, "SELECT snapshot FROM arte_ai_automation_run WHERE owner_key = :owner AND id = :id")
                .mapValue(String.class).one().publishOn(Schedulers.boundedElastic()).map(value -> JSON.readValue(value, Run.class));
    }

    @Override
    public Mono<List<Run>> recent(ExecutionOwner owner, String resourceType, String resourceId) {
        return recentByKey(owner, CanonicalJson.key(resourceType, resourceId));
    }

    @Override
    public Mono<List<Run>> recentChapterReviews(ExecutionOwner owner, String resourceType, String resourceId) {
        return recentByKey(owner, chapterReviewTargetKey(resourceType, resourceId));
    }

    private Mono<List<Run>> recentByKey(ExecutionOwner owner, String targetKey) {
        return database.sql("""
                SELECT snapshot FROM arte_ai_automation_run WHERE owner_key = :owner AND target_key = :target
                ORDER BY updated_at DESC, id LIMIT 20
                """).bind("owner", ownerKey(owner)).bind("target", targetKey)
                .mapValue(String.class).all().publishOn(Schedulers.boundedElastic()).map(value -> JSON.readValue(value, Run.class)).collectList();
    }

    @Override
    public Mono<Boolean> insertRun(ExecutionOwner owner, Run run, Instant now) {
        var target = run.intent().target();
        String targetKey = run.intent().kind() == com.arte.ai.pojo.automation.Automation.Kind.CHAPTER_REVIEW
                ? chapterReviewTargetKey(target.resourceType(), target.resourceId())
                : CanonicalJson.key(target.resourceType(), target.resourceId());
        return encode(run).flatMap(snapshot -> rowsChanged(runSql(owner, run.id(), """
                INSERT INTO arte_ai_automation_run (owner_key, id, target_key, intent_hash, revision, snapshot, updated_at)
                VALUES (:owner, :id, :target, :digest, :revision, :snapshot, :at)
                """).bind("target", targetKey).bind("digest", run.intentHash())
                        .bind("revision", run.revision()).bind("snapshot", snapshot).bind("at", utc(now))))
                .onErrorReturn(DuplicateKeyException.class, false);
    }

    private static String chapterReviewTargetKey(String resourceType, String resourceId) {
        return CanonicalJson.key("chapter-review", resourceType, resourceId);
    }

    @Override
    public Mono<Boolean> updateRun(ExecutionOwner owner, Run run, long expected, Instant now) {
        return encode(run).flatMap(snapshot -> rowsChanged(runSql(owner, run.id(), """
                UPDATE arte_ai_automation_run SET revision = :revision, snapshot = :snapshot, updated_at = :at
                WHERE owner_key = :owner AND id = :id AND revision = :expected
                """).bind("revision", run.revision()).bind("snapshot", snapshot).bind("at", utc(now)).bind("expected", expected)));
    }

    private Mono<Boolean> rowsChanged(DatabaseClient.GenericExecuteSpec query) {
        return transactions.requireWritable().then(query.fetch().rowsUpdated()).map(count -> count == 1);
    }

    private DatabaseClient.GenericExecuteSpec skillSql(ExecutionOwner owner, DefinitionRef ref, String sql) {
        return database.sql(sql).bind("owner", ownerKey(owner)).bind("skill", skillKey(owner, ref.id()))
                .bind("version", WritingSkill.versionNumber(ref));
    }

    private DatabaseClient.GenericExecuteSpec runSql(ExecutionOwner owner, String id, String sql) {
        return database.sql(sql).bind("owner", ownerKey(owner)).bind("id", id);
    }

    private static Mono<String> encode(Object value) {
        return Mono.fromCallable(() -> JSON.writeValueAsString(value)).subscribeOn(Schedulers.boundedElastic());
    }

    private static String ownerKey(ExecutionOwner owner) {
        return CanonicalJson.digest(owner);
    }

    private static String skillKey(ExecutionOwner owner, String id) {
        return CanonicalJson.key(ownerKey(owner), id);
    }

    private static SkillRecord skillRecord(Row row) {
        return new SkillRecord(row.get("version_no", Long.class), row.get("state", String.class),
                row.get("definition", String.class), row.get("trial_run_id", String.class),
                row.get("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Version decodeSkill(SkillRecord row) {
        var draft = JSON.readValue(row.definition(), Draft.class);
        return new Version(new DefinitionRef("skill", draft.skillId(), Long.toString(row.version())),
                draft, State.valueOf(row.state()), row.trial(), row.updated());
    }

    /**
     * 从连接读取的 Skill 固定定义和状态字段。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:32 ✾
     */
    private record SkillRecord(long version, String state, String definition, String trial, Instant updated) {
    }
}
