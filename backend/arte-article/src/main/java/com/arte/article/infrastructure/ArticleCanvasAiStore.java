package com.arte.article.infrastructure;

import com.arte.ai.api.entry.PreparedActionService;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleCanvasAi.Turn;
import com.arte.core.pojo.reference.ResourceVersionRef;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * 画布 AI 固定资料、轮次、候选和采纳记录的数据库格式。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
public final class ArticleCanvasAiStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleCanvasAiStore() {
    }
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

}
