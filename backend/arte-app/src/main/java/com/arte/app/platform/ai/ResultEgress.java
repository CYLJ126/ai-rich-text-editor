package com.arte.app.platform.ai;

import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.app.platform.ai.AiControlData.EgressPolicyView;
import com.arte.app.platform.persistence.PlatformJson;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/** 仅供 DashScope 结果下载。策略快照和所有可持久化的错误均不含签名地址。 */
final class ResultEgress {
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
