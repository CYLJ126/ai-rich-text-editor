package com.arte.app.platform.ai;

import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.app.platform.ai.AiControlData.EgressPolicyView;
import com.arte.app.platform.persistence.PlatformJson;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/** DashScope 原任务查询状态和结果下载策略。策略快照和所有可持久化的错误均不含签名地址。 */
final class ResultEgress {
    static final String QUERY_AUTHORIZATION = "WAITING_QUERY_AUTHORIZATION";
    static final String QUERY_CREDENTIAL = "WAITING_QUERY_CREDENTIAL";
    static final String QUERY_RETRY = "RETRYING_QUERY";
    static final List<String> QUERY_STATES = List.of(QUERY_AUTHORIZATION, QUERY_CREDENTIAL, QUERY_RETRY);

    private ResultEgress() {}

    static Mono<EgressPolicyView> policy(DatabaseClient db, PlatformJson json) {
        return db.sql("SELECT version, payload FROM arte_ai_result_egress_policy WHERE provider_id = 'qwen'")
                .map((row, metadata) -> new EgressPolicyView(row.get("version", Long.class),
                        List.of(json.read(row.get("payload", String.class), String[].class))))
                .one().switchIfEmpty(Mono.error(() -> new IllegalStateException("Download policy unavailable")));
    }

    static HttpEgressPolicy authorize(URI uri, EgressPolicyView snapshot) {
        if (!ImageGenerationHttp.allowedImage(uri)) {
            throw new ImageGenerationHttp.Rejected("MEDIA_DOWNLOAD_TARGET_REJECTED", true);
        }
        String origin = "https://" + uri.getHost().toLowerCase(Locale.ROOT);
        if (!snapshot.origins().contains(origin)) {
            throw new Blocked(origin, snapshot.version());
        }
        return new HttpEgressPolicy(() -> List.of(URI.create(origin)));
    }

    // 与管理员保存共用同一策略行锁，避免在放行和任务休眠之间丢失唤醒。
    static Mono<Long> lockVersion(DatabaseClient db) {
        return db.sql("SELECT version FROM arte_ai_result_egress_policy WHERE provider_id='qwen' FOR SHARE")
                .mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new IllegalStateException("Download policy unavailable")));
    }

    static Mono<Void> wake(DatabaseClient db, List<String> origins) {
        if (origins.isEmpty()) return Mono.empty();
        return db.sql("""
                UPDATE arte_ai_media_delivery d JOIN arte_ai_media_remote_task t USING (invocation_key)
                JOIN arte_ai_outbox o USING (invocation_key)
                SET o.lease_until = 0, d.delivery_state = 'RETRYING', d.origin = NULL, d.policy_version = NULL
                WHERE d.provider_id = 'qwen' AND d.delivery_state = 'WAITING_POLICY' AND d.origin IN (:origins)
                  AND t.phase = 'SUCCEEDED' AND t.save_until > TIMESTAMPDIFF(MICROSECOND, '1970-01-01', UTC_TIMESTAMP(3)) DIV 1000
                  AND o.kind = 'DISPATCH' AND o.work_class = 'MEDIA' AND o.delivered = 0 AND o.finished = 0 AND o.worker_id IS NULL
                """).bind("origins", origins).then();
    }

    static final class Blocked extends RuntimeException {
        final String origin;
        final long version;

        Blocked(String origin, long version) {
            super("MEDIA_DOWNLOAD_POLICY_BLOCKED");
            this.origin = origin;
            this.version = version;
        }
    }
}
