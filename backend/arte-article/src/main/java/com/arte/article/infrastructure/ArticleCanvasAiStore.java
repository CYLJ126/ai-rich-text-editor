package com.arte.article.infrastructure;

import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleCanvasAi.Turn;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * 本人画布 AI 的不可变资料、轮次与采纳记录；所有对象读取先限定主体和完整文章范围。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
public final class ArticleCanvasAiStore {

    private final JdbcTemplate jdbc;
    private final boolean available;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String OWN = "tenant_id=? AND workspace_id=? AND article_id=? AND subject_id=? AND owner_key=? AND ";

    public record Material(String id, String subjectId, String subjectName, ArticleCanvasAi.Prepare request,
                           ResourceVersionRef reference,
                           String basisSource, String basisDigest, String selectionDigest, String inputJson,
                           String inputDigest,
                           List<ResourceVersionRef> references, List<String> historyTurns, List<String> truncations,
                           String preparedExecutionId, String releaseRef, Instant deadline, Instant expiresAt,
                           PreparedActionService.Preview preview) {
    }

    public record Thread(String id, ArticleCanvasAi.TargetRef target, String subjectId, String canvasType,
                         String canvasDraftId, long version, String headTurnId, String activeTurnId,
                         Instant updatedAt) {
    }

    public record Candidate(String id, String turnId, String threadId, String materialId, String resultDigest,
                            String schemaId,
                            JsonNode result, String source, String sourceDigest, JsonNode diff, Instant expiresAt) {
    }

    public record Adoption(String id, String candidateId, String threadId, String canvasDraftId, String editorInstance,
                           ArticleCanvasAi.DraftRef targetDraft, String beforeSource, String beforeDigest,
                           String afterDigest,
                           long afterVersion, String state, Instant createdAt) {
    }

    public ArticleCanvasAiStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
        boolean ready = true;
        try {
            for (String table : List.of("material", "thread", "turn", "candidate", "adoption")) {
                String columns = "turn".equals(table) ? "id,candidate_state,lease_until,fencing,next_attempt_at" : "id";
                jdbc.queryForList("SELECT " + columns + " FROM arte_article_canvas_ai_" + table + " WHERE 1=0");
            }
        } catch (DataAccessException missing) {
            ready = false;
        }
        available = ready;
    }

    public boolean available() {
        return available;
    }

    private static Object[] own(ArticleCanvasAi.TargetRef target, String subject, String id) {
        return new Object[]{target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject, ContentDigests.sha256(subject), id};
    }

    private <T> Optional<T> get(String table, ArticleCanvasAi.TargetRef target, String subject, String id, boolean lock, Class<T> type) {
        return jdbc.query("SELECT body_json FROM arte_article_canvas_ai_" + table + " WHERE " + OWN + "id=?" + (lock ? " FOR UPDATE" : ""),
                (row, index) -> JSON.readValue(row.getString(1), type), own(target, subject, id)).stream().findFirst();
    }

    public Optional<Material> material(ArticleCanvasAi.TargetRef target, String subject, String id) {
        return get("material", target, subject, id, false, Material.class);
    }

    public static Material decodeMaterial(String body) {
        return JSON.readValue(body, Material.class);
    }

    public static String encodeMaterial(Material material) {
        return JSON.writeValueAsString(material);
    }

    public static Thread decodeThread(String body) {
        return JSON.readValue(body, Thread.class);
    }

    public static String encodeThread(Thread thread) {
        return JSON.writeValueAsString(thread);
    }

    public static Turn decodeTurn(String body) {
        return JSON.readValue(body, Turn.class);
    }

    public static String encodeTurn(Turn turn) {
        return JSON.writeValueAsString(turn);
    }

    public static Candidate decodeCandidate(String body) {
        return JSON.readValue(body, Candidate.class);
    }

    public static String encodeCandidate(Candidate candidate) {
        return JSON.writeValueAsString(candidate);
    }

    public static Adoption decodeAdoption(String body) {
        return JSON.readValue(body, Adoption.class);
    }

    public static String encodeAdoption(Adoption adoption) {
        return JSON.writeValueAsString(adoption);
    }

    public Optional<Thread> thread(ArticleCanvasAi.TargetRef target, String subject, String id, boolean lock) {
        return get("thread", target, subject, id, lock, Thread.class);
    }

    public Optional<Turn> turn(ArticleCanvasAi.TargetRef target, String subject, String id, boolean lock) {
        return get("turn", target, subject, id, lock, Turn.class);
    }

    public Optional<Candidate> candidate(ArticleCanvasAi.TargetRef target, String subject, String id) {
        return get("candidate", target, subject, id, false, Candidate.class);
    }

    public Optional<Adoption> adoption(ArticleCanvasAi.TargetRef target, String subject, String id, boolean lock) {
        return get("adoption", target, subject, id, lock, Adoption.class);
    }

    public Optional<Material> prepared(ArticleCanvasAi.TargetRef target, String subject, String prepareId) {
        return jdbc.query("SELECT body_json FROM arte_article_canvas_ai_material WHERE " + OWN + "prepare_id=? FOR UPDATE",
                (row, index) -> JSON.readValue(row.getString(1), Material.class), own(target, subject, prepareId)).stream().findFirst();
    }

    public Optional<Turn> materialTurn(ArticleCanvasAi.TargetRef target, String subject, String materialId) {
        return jdbc.query("SELECT body_json FROM arte_article_canvas_ai_turn WHERE " + OWN + "material_id=?",
                (row, index) -> JSON.readValue(row.getString(1), Turn.class), own(target, subject, materialId)).stream().findFirst();
    }

    public Optional<Turn> operation(ArticleCanvasAi.TargetRef target, String subject, String key) {
        return jdbc.query("SELECT body_json FROM arte_article_canvas_ai_turn WHERE " + OWN + "operation_key=?",
                (row, index) -> JSON.readValue(row.getString(1), Turn.class), own(target, subject, key)).stream().findFirst();
    }

    public void insertMaterial(Material material) {
        ArticleCanvasAi.TargetRef target = material.request().target();
        jdbc.update("INSERT INTO arte_article_canvas_ai_material(id,tenant_id,workspace_id,article_id,subject_id,owner_key,prepare_id,body_json,expires_at,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                material.id(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), material.subjectId(), ContentDigests.sha256(material.subjectId()), null,
                encodeMaterial(material), Timestamp.from(material.expiresAt()), Timestamp.from(Instant.now()));
    }

    public void prepared(Material material) {
        jdbc.update("UPDATE arte_article_canvas_ai_material SET prepare_id=?,body_json=?,expires_at=? WHERE " + OWN + "id=? AND prepare_id IS NULL",
                material.preview().prepareId(), encodeMaterial(material), Timestamp.from(material.expiresAt()),
                material.request().target().scope().tenantId(), material.request().target().scope().workspaceId(), material.request().target().articleId(), material.subjectId(), ContentDigests.sha256(material.subjectId()), material.id());
    }

    public void insertThread(Thread thread) {
        ArticleCanvasAi.TargetRef target = thread.target();
        jdbc.update("INSERT INTO arte_article_canvas_ai_thread(id,tenant_id,workspace_id,article_id,subject_id,owner_key,branch_id,version,active_turn_id,body_json,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                thread.id(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), thread.subjectId(), ContentDigests.sha256(thread.subjectId()), target.branch().key(), thread.version(),
                thread.activeTurnId(), encodeThread(thread), Timestamp.from(thread.updatedAt()));
    }

    public boolean updateThread(Thread next, long expected) {
        return jdbc.update("UPDATE arte_article_canvas_ai_thread SET version=?,active_turn_id=?,body_json=?,updated_at=? WHERE " + OWN + "id=? AND version=?",
                next.version(), next.activeTurnId(), encodeThread(next), Timestamp.from(next.updatedAt()), next.target().scope().tenantId(),
                next.target().scope().workspaceId(), next.target().articleId(), next.subjectId(), ContentDigests.sha256(next.subjectId()), next.id(), expected) == 1;
    }

    public void insertTurn(ArticleCanvasAi.TargetRef target, String subject, Turn turn) {
        jdbc.update("INSERT INTO arte_article_canvas_ai_turn(id,thread_id,tenant_id,workspace_id,article_id,subject_id,owner_key,material_id,operation_key,request_digest,execution_state,candidate_state,body_json,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                turn.id(), turn.threadId(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject, ContentDigests.sha256(subject), turn.materialId(),
                turn.operationKey(), turn.requestDigest(), turn.executionState(), turn.candidateState(), encodeTurn(turn), Timestamp.from(turn.createdAt()));
    }

    public void updateTurn(ArticleCanvasAi.TargetRef target, String subject, Turn turn) {
        jdbc.update("UPDATE arte_article_canvas_ai_turn SET execution_state=?,candidate_state=?,body_json=? WHERE " + OWN + "id=?",
                turn.executionState(), turn.candidateState(), encodeTurn(turn), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject, ContentDigests.sha256(subject), turn.id());
    }

    public void insertCandidate(ArticleCanvasAi.TargetRef target, String subject, Candidate candidate) {
        jdbc.update("INSERT INTO arte_article_canvas_ai_candidate(id,turn_id,tenant_id,workspace_id,article_id,subject_id,owner_key,body_json,expires_at) VALUES(?,?,?,?,?,?,?,?,?)",
                candidate.id(), candidate.turnId(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject, ContentDigests.sha256(subject),
                encodeCandidate(candidate), Timestamp.from(candidate.expiresAt()));
    }

    public void insertAdoption(ArticleCanvasAi.TargetRef target, String subject, Adoption adoption) {
        jdbc.update("INSERT INTO arte_article_canvas_ai_adoption(id,candidate_id,tenant_id,workspace_id,article_id,subject_id,owner_key,body_json) VALUES(?,?,?,?,?,?,?,?)",
                adoption.id(), adoption.candidateId(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject, ContentDigests.sha256(subject), encodeAdoption(adoption));
    }

    public void updateAdoption(ArticleCanvasAi.TargetRef target, String subject, Adoption adoption) {
        jdbc.update("UPDATE arte_article_canvas_ai_adoption SET body_json=? WHERE " + OWN + "id=?", encodeAdoption(adoption),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject, ContentDigests.sha256(subject), adoption.id());
    }

    public List<Thread> threads(ArticleCanvasAi.TargetRef target, String subject, String before, int limit) {
        Cursor cursor = cursor(before);
        return jdbc.query("SELECT body_json FROM arte_article_canvas_ai_thread WHERE " + OWN + "branch_id=? AND (updated_at<? OR (updated_at=? AND id<?)) ORDER BY updated_at DESC,id DESC LIMIT ?",
                (row, index) -> JSON.readValue(row.getString(1), Thread.class), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                subject, ContentDigests.sha256(subject), target.branch().key(), Timestamp.from(cursor.at()), Timestamp.from(cursor.at()), cursor.id(), limit);
    }

    public List<Turn> turns(ArticleCanvasAi.TargetRef target, String subject, String threadId, String before, int limit) {
        Cursor cursor = cursor(before);
        return jdbc.query("SELECT body_json FROM arte_article_canvas_ai_turn WHERE " + OWN + "thread_id=? AND (created_at<? OR (created_at=? AND id<?)) ORDER BY created_at DESC,id DESC LIMIT ?",
                (row, index) -> JSON.readValue(row.getString(1), Turn.class), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                subject, ContentDigests.sha256(subject), threadId, Timestamp.from(cursor.at()), Timestamp.from(cursor.at()), cursor.id(), limit);
    }

    /**
     * 画布 AI 历史列表的排他时间与标识游标。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 07:42 ✾
     */
    public record Cursor(Instant at, String id) {
    }

    public static Cursor cursor(String encoded) {
        if (encoded == null) {
            return new Cursor(Instant.parse("9999-01-01T00:00:00Z"), "~");
        }
        if (encoded.length() > 256) {
            throw new IllegalArgumentException("invalid canvas cursor");
        }
        String[] pair = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split("\\|", -1);
        if (pair.length != 2 || !pair[1].matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("invalid canvas cursor");
        }
        return new Cursor(Instant.parse(pair[0]), pair[1]);
    }

    public static String cursor(Instant time, String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((time + "|" + id).getBytes(StandardCharsets.UTF_8));
    }

    public record Work(String turnId, String subjectId, ArticleCanvasAi.TargetRef target, String operationKey,
                       long fencing) {
    }

    /**
     * 画布 AI 工作者在当前租约内读取的轮次和固定资料。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 08:16 ✾
     */
    public record WorkerInput(Turn turn, Material material) {
    }

    public List<Work> pending() {
        Timestamp now = Timestamp.from(Instant.now());
        return jdbc.query("SELECT t.id,t.subject_id,m.body_json,t.operation_key,t.fencing FROM arte_article_canvas_ai_turn t JOIN arte_article_canvas_ai_material m ON m.id=t.material_id "
                        + "WHERE (t.execution_state IN ('SUBMITTING','QUEUED','RUNNING','CANCEL_REQUESTED','UNKNOWN') OR (t.execution_state='SUCCEEDED' AND t.candidate_state='VALIDATING')) AND (t.next_attempt_at IS NULL OR t.next_attempt_at<=?) "
                        + "AND (t.lease_until IS NULL OR t.lease_until<=?) ORDER BY t.created_at LIMIT 20",
                (row, index) -> new Work(row.getString(1), row.getString(2), JSON.readValue(row.getString(3), Material.class).request().target(), row.getString(4), row.getLong(5)), now, now);
    }

    public boolean claim(Work work) {
        Timestamp now = Timestamp.from(Instant.now());
        return jdbc.update("UPDATE arte_article_canvas_ai_turn SET lease_until=?,fencing=fencing+1 WHERE id=? AND fencing=? AND (lease_until IS NULL OR lease_until<=?)",
                Timestamp.from(Instant.now().plusSeconds(30)), work.turnId(), work.fencing(), now) == 1;
    }

    public boolean leaseCurrent(Work work) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM arte_article_canvas_ai_turn WHERE id=? AND fencing=? AND lease_until>?)",
                Boolean.class, work.turnId(), work.fencing() + 1, Timestamp.from(Instant.now())));
    }

    public void release(Work work) {
        jdbc.update("UPDATE arte_article_canvas_ai_turn SET lease_until=NULL,next_attempt_at=? WHERE id=? AND fencing=?",
                Timestamp.from(Instant.now().plusSeconds(3)), work.turnId(), work.fencing() + 1);
    }
}
