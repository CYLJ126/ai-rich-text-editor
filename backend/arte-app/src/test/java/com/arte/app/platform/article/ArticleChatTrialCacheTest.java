package com.arte.app.platform.article;

import com.arte.ai.application.support.AdmissionException;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ArticleChatTrialCacheTest {
    private final PlatformJson json = new PlatformJson();
    private final ArticleChatTrialCache.Audience audience =
            new ArticleChatTrialCache.Audience("tenant", "space", "writer", "chat", "article", "1", null, null);
    private final ArticleChatTrialCache.Proof proof = new ArticleChatTrialCache.Proof(audience, List.of(
            new ArticleChatTrialCache.SignedEvidence(
                    new ResourceVersionRef("article", "article", "1", null, "@md1:trial-evidence:start:end",
                            ContentDigests.sha256("document"), null), ContentDigests.sha256("excerpt"))));

    @Test
    void defaultKeyCanVerifySelectionsAcrossInstancesWithTheSameDeploymentSecret() {
        var first = cache("v1", "", jwtSecret((byte) 1));
        var sameDeployment = cache("v1", "", jwtSecret((byte) 1));
        var otherDeployment = cache("v1", "", jwtSecret((byte) 2));

        String token = first.sign(proof);
        assertEquals(proof, sameDeployment.verify(token, audience));
        assertThrows(AdmissionException.class, () -> otherDeployment.verify(token, audience));
    }

    @Test
    void explicitKeyContinuesToSignAndVerifyWithoutUsingTheJwtSecret() {
        String keys = "dedicated=" + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var first = cache("dedicated", keys, "");
        var restarted = cache("dedicated", keys, jwtSecret((byte) 1));

        assertEquals(proof, restarted.verify(first.sign(proof), audience));
        assertThrows(IllegalArgumentException.class, () -> cache("v1", "", ""));
    }

    private ArticleChatTrialCache cache(String keyId, String keys, String jwt) {
        return new ArticleChatTrialCache(null, json, "test", Duration.ofMinutes(3), keyId, keys, jwt);
    }

    private static String jwtSecret(byte value) {
        byte[] secret = new byte[64];
        Arrays.fill(secret, value);
        return Base64.getEncoder().encodeToString(secret);
    }
}
