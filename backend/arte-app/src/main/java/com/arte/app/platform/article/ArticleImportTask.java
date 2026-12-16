package com.arte.app.platform.article;

import com.arte.article.application.ArticleMarkdownArchive.FileReview;
import com.arte.article.contract.ArticleCollaboration.ImportBatch;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 定义批量 Markdown 导入任务的状态、预览、结果和临时文件记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
final class ArticleImportTask {
    private ArticleImportTask() {}

    /** 业务状态包含上传、校验、确认、提交和终态，清理由独立状态跟踪。 */
    enum State {
        WAITING_UPLOAD, UPLOADING, SCAN_PENDING, SCANNING, PREVIEW_READY,
        IMPORT_PENDING, IMPORTING, COMMITTING, SUCCEEDED, FAILED, CANCELLED, EXPIRED;

        boolean terminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == EXPIRED;
        }
    }

    /** 用户确认的普通或兼容导入方式。 */
    enum Mode { STANDARD, COMPATIBLE }
    /** 归档源文件、已锁定的导入计划和可供查看的诊断明细。 */
    enum Kind { SOURCE, PLAN, REVIEW }
    /** 临时对象状态，VERIFY 表示删除后仍需等待再次核验。 */
    enum ArtifactState { RESERVED, WRITING, SEALED, VERIFY, DELETED }

    /** 导入目标、文件名和上传前声明的字节数。 */
    record Create(Scope scope, String targetFolderId, String fileName, long size) {}
    /** 用户确认的计划版本、摘要和导入方式。 */
    record Confirm(int planVersion, String planSha256, Mode mode) {}
    /** 与具体计划绑定的校验统计及可用确认方式。 */
    record Preview(int planVersion, String planSha256, int articleCount, int attachmentCount,
                   int compatibleArticleCount, int repairedIssueCount, int blockingIssueCount,
                   boolean folders, List<Mode> allowedModes) {}
    /** 分批返回的逐篇诊断、归档级告警和下一批偏移量。 */
    record Review(List<FileReview> reviews, List<String> warnings, Integer next) {}
    /** 返回给操作者的任务详情、可用动作和业务结果。 */
    record View(String id, State state, List<String> actions, String targetFolderId, String fileName, long size,
                Instant createdAt, Instant confirmDeadlineAt, Preview preview, ImportBatch result,
                String errorCode, String errorMessage) {}
    /** 按游标读取的导入记录，以及当前是否接收新任务。 */
    record Page(List<View> items, String next, boolean accepting) {}

    /** 持久化任务及其业务租约、清理代次和计划指针。 */
    record Row(String id, String owner, Scope scope, String folder, String requestHash, String name, long size,
               State state, String source, String plan, String review, Preview preview, Mode mode, Long authorizationEpoch,
               long epoch, int scans, int imports, long cleanupEpoch, int cleanupAttempts,
               LocalDateTime createdAt, LocalDateTime availableAt, LocalDateTime confirmDeadline, LocalDateTime stageDeadline,
               ImportBatch result, String errorCode, String errorMessage) {
        View view() {
            List<String> actions = switch (state) {
                case WAITING_UPLOAD -> List.of("UPLOAD", "CANCEL");
                case UPLOADING, SCAN_PENDING, SCANNING, IMPORT_PENDING, IMPORTING -> List.of("CANCEL");
                case PREVIEW_READY -> preview.allowedModes().isEmpty() ? List.of("VIEW_REVIEW", "CANCEL")
                        : List.of("VIEW_REVIEW", "CONFIRM", "CANCEL");
                default -> List.of();
            };
            return new View(id, state, actions, folder, name, size, utc(createdAt), utc(confirmDeadline),
                    preview, result, errorCode, errorMessage);
        }
    }

    /** 临时对象的登记凭据，包含所属尝试和最晚写入时间。 */
    record Artifact(String id, String taskId, long epoch, Kind kind, String key, long size, String sha256,
                    ArtifactState state, String uploadId, LocalDateTime writeUntil) {
        Instant deadline() {
            return utc(writeUntil);
        }
    }

    static Instant utc(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }
}
