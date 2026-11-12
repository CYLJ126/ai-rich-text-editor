package com.arte.ainew.infrastructure.automation;

import com.arte.ainew.pojo.automation.Automation.Run;
import com.arte.ainew.pojo.automation.WritingSkill;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 跨实例共享的 Skill 固定版本与运行检查点。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class JdbcAutomationStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcAutomationStore(DataSource source) {
        jdbc = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        jdbc.queryForList("select owner_key,version_no from arte_ai_skill_version where 1=0");
        jdbc.queryForList("select owner_key,target_key,revision from arte_ai_automation_run where 1=0");
    }

    public <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    public Optional<WritingSkill.Version> skill(ExecutionOwner owner, DefinitionRef ref) {
        return skill(owner, ref, false);
    }

    public Optional<WritingSkill.Version> skill(ExecutionOwner owner, DefinitionRef ref, boolean lock) {
        return jdbc.query("select * from arte_ai_skill_version where owner_key=? and skill_key=? and version_no=?"
                        + (lock ? " for update" : ""), JdbcAutomationStore::skillRow, ownerKey(owner), skillKey(owner, ref.id()),
                version(ref)).stream().findFirst();
    }

    public List<WritingSkill.Version> skills(ExecutionOwner owner) {
        return jdbc.query("""
                select * from arte_ai_skill_version where owner_key=? order by updated_at desc,skill_key,version_no desc limit 100
                """, JdbcAutomationStore::skillRow, ownerKey(owner));
    }

    public long lastVersion(ExecutionOwner owner, String id) {
        Long result = jdbc.queryForObject("select max(version_no) from arte_ai_skill_version where owner_key=? and skill_key=?",
                Long.class, ownerKey(owner), skillKey(owner, id));
        return result == null ? 0 : result;
    }

    public boolean insertSkill(ExecutionOwner owner, WritingSkill.Version value) {
        try {
            jdbc.update("""
                            insert into arte_ai_skill_version (owner_key,skill_key,version_no,state,definition,trial_run_id,updated_at)
                            values (?,?,?,?,?,?,?)
                            """, ownerKey(owner), skillKey(owner, value.reference().id()), version(value.reference()), value.state().name(),
                    JSON.writeValueAsString(value.draft()), value.trialRunId(), Timestamp.from(value.updatedAt()));
            return true;
        } catch (DuplicateKeyException existing) {
            return false;
        }
    }

    public boolean changeSkill(ExecutionOwner owner, WritingSkill.Version value, WritingSkill.State expected) {
        return jdbc.update("""
                        update arte_ai_skill_version set state=?,trial_run_id=?,updated_at=?
                        where owner_key=? and skill_key=? and version_no=? and state=?
                        """, value.state().name(), value.trialRunId(), Timestamp.from(value.updatedAt()), ownerKey(owner),
                skillKey(owner, value.reference().id()), version(value.reference()), expected.name()) == 1;
    }

    public Optional<Run> run(ExecutionOwner owner, String id) {
        return jdbc.query("select snapshot from arte_ai_automation_run where owner_key=? and id=?",
                (row, index) -> JSON.readValue(row.getString(1), Run.class), ownerKey(owner), id).stream().findFirst();
    }

    public List<Run> recent(ExecutionOwner owner, String resourceType, String resourceId) {
        return jdbc.query("""
                select snapshot from arte_ai_automation_run where owner_key=? and target_key=? order by updated_at desc,id limit 20
                """, (row, index) -> JSON.readValue(row.getString(1), Run.class), ownerKey(owner), CanonicalJson.key(resourceType, resourceId));
    }

    public boolean insertRun(ExecutionOwner owner, Run value, Instant now) {
        try {
            jdbc.update("""
                            insert into arte_ai_automation_run (owner_key,id,target_key,intent_hash,revision,snapshot,updated_at) values (?,?,?,?,?,?,?)
                            """, ownerKey(owner), value.id(), CanonicalJson.key(value.intent().target().resourceType(), value.intent().target().resourceId()),
                    value.intentHash(), value.revision(), JSON.writeValueAsString(value), Timestamp.from(now));
            return true;
        } catch (DuplicateKeyException existing) {
            return false;
        }
    }

    public boolean updateRun(ExecutionOwner owner, Run value, long expected, Instant now) {
        return jdbc.update("""
                update arte_ai_automation_run set revision=?,snapshot=?,updated_at=? where owner_key=? and id=? and revision=?
                """, value.revision(), JSON.writeValueAsString(value), Timestamp.from(now), ownerKey(owner), value.id(), expected) == 1;
    }

    private static WritingSkill.Version skillRow(ResultSet row, int index) throws SQLException {
        WritingSkill.Draft draft = JSON.readValue(row.getString("definition"), WritingSkill.Draft.class);
        return new WritingSkill.Version(new DefinitionRef("skill", draft.skillId(), Long.toString(row.getLong("version_no"))),
                draft, WritingSkill.State.valueOf(row.getString("state")), row.getString("trial_run_id"),
                row.getTimestamp("updated_at").toInstant());
    }

    public static long version(DefinitionRef ref) {
        ref.requireType("skill");
        if (!ref.version().matches("[1-9][0-9]{0,5}")) {
            throw new IllegalArgumentException("Invalid Skill version");
        }
        return Long.parseLong(ref.version());
    }

    private static String ownerKey(ExecutionOwner owner) {
        return CanonicalJson.digest(owner);
    }

    private static String skillKey(ExecutionOwner owner, String id) {
        return CanonicalJson.key(ownerKey(owner), id);
    }
}
