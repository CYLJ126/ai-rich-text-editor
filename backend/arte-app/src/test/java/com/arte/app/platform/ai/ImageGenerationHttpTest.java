package com.arte.app.platform.ai;

import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.GenerationJson;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.infrastructure.provider.ImageGenerationRoute;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.execution.Usage;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用固定供应商协议样例验证图片、用量、原任务关联和下载目标约束。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
class ImageGenerationHttpTest {
    @Test
    void pollDistinguishesDeniedCredentialsFromTemporaryAuthorityFailure() {
        var connection = new ConnectionDefinition(new DefinitionRef("connection", "qwen-ai", "1"),
                "qwen", ImageGenerationRoute.QWEN_PROTOCOL, URI.create("https://dashscope.aliyuncs.com/api/v1"),
                null, ConnectionDefinition.State.ENABLED, Duration.ofSeconds(2), Duration.ofSeconds(10), 65536);
        var denied = new ImageGenerationHttp((ref, context) -> Mono.error(GenerationException.beforeSend("CREDENTIAL_NOT_AVAILABLE")),
                null, null, null);
        assertEquals("MEDIA_CREDENTIAL_UNAVAILABLE", assertThrows(ImageGenerationHttp.Rejected.class,
                () -> denied.poll(connection, "original", null).block()).getMessage());
        var unavailable = GenerationException.transientBeforeSend("CREDENTIAL_AUTHORITY_UNAVAILABLE");
        var retry = new ImageGenerationHttp((ref, context) -> Mono.error(unavailable), null, null, null);
        assertSame(unavailable, assertThrows(GenerationException.class, () -> retry.poll(connection, "original", null).block()));
    }

    @Test
    void onlyAnOriginalTaskCanUseANewerPolicyThatStillAllowsItsApi() {
        var connection = new ConnectionDefinition(new DefinitionRef("connection", "qwen-ai", "1"),
                "qwen", ImageGenerationRoute.QWEN_PROTOCOL, URI.create("https://dashscope.aliyuncs.com/api/v1"),
                null, ConnectionDefinition.State.ENABLED, Duration.ofSeconds(2), Duration.ofSeconds(10), 65536);
        var origins = new java.util.ArrayList<>(List.of(URI.create("https://dashscope.aliyuncs.com")));
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("policy", new HttpEgressPolicy(() -> origins, () -> 3L));
        var http = new ImageGenerationHttp(null, null, null, factory.getBeanProvider(HttpEgressPolicy.class));
        assertFalse(http.authorized(connection, 2).block());
        assertTrue(http.authorized(connection, 3).block());
        assertTrue(http.authorizedForPoll(connection).block());
        origins.clear();
        assertThrows(ImageGenerationHttp.Rejected.class, () -> http.authorizedForPoll(connection).block());
        assertThrows(ImageGenerationHttp.Rejected.class, () -> http.authorized(connection, 3).block());
    }

    @Test
    void onlyAnExplicitDownloadOriginAllowsTheSignedResult() {
        String origin = "https://dashscope-a717.oss-accelerate.aliyuncs.com";
        var url = URI.create(origin + ":443/private.png?signature=secret");
        var blocked = assertThrows(ResultEgress.Blocked.class, () -> ResultEgress.authorize(url,
                new AiControlData.EgressPolicyView(7, java.util.List.of("https://dashscope.aliyuncs.com"))));
        assertEquals(origin, blocked.origin);
        assertEquals(7, blocked.version);
        assertFalse(blocked.toString().contains("secret"));
        var approved = new AiControlData.EgressPolicyView(8, java.util.List.of(origin));
        assertNotNull(ResultEgress.authorize(url, approved));
        assertThrows(ImageGenerationHttp.Rejected.class, () -> ResultEgress.authorize(URI.create(origin + ":8080/a"), approved));
        assertThrows(ImageGenerationHttp.Rejected.class, () -> ResultEgress.authorize(URI.create("https://example.org"), approved));
    }

    @Test
    void openAiPreservesUsageEvenWhenTheImageCannotBeDecoded() {
        ImageGenerationHttp.Reply reply = ImageGenerationHttp.openAiReply(GenerationJson.mapper(4096).readTree("""
                {"data":[{"b64_json":"aW1hZ2U="}],"usage":{"input_tokens":12,"output_tokens":33}}
                """));
        assertEquals("SUCCEEDED", reply.phase());
        assertEquals(new Usage(Usage.Basis.PROVIDER_REPORTED, 12L, 33L, null), reply.usage());
        assertArrayEquals("image".getBytes(java.nio.charset.StandardCharsets.US_ASCII), reply.bytes());
        ImageGenerationHttp.Reply broken = ImageGenerationHttp.openAiReply(GenerationJson.mapper(4096).readTree("""
                {"data":[{"b64_json":"invalid!"}],"usage":{"input_tokens":12,"output_tokens":33}}
                """));
        assertNull(broken.bytes());
        assertEquals(reply.usage(), broken.usage());
    }

    @Test
    void qwenAcceptsOnlyTheFixedTaskAndAnAuthorizedPrivateDownloadForm() {
        ImageGenerationHttp.Reply reply = ImageGenerationHttp.qwenReply(GenerationJson.mapper(4096).readTree("""
                {"output":{"task_id":"original","task_status":"SUCCEEDED","choices":[{"message":{"content":[
                  {"image":"https://dashscope-result-sz.oss-cn-shenzhen.aliyuncs.com/output.png?signature=hidden"}
                ]}}]},"usage":{"output_image_count":1}}
                """), "original");
        assertEquals(1, reply.images());
        assertTrue(ImageGenerationHttp.allowedImage(reply.url()));
        assertFalse(reply.toString().contains("signature"));
        assertFalse(ImageGenerationHttp.allowedImage(URI.create("https://dashscope-result.oss-cn-shenzhen.aliyuncs.com.other.example/file")));
        assertFalse(ImageGenerationHttp.allowedImage(URI.create("http://dashscope-result.oss-cn-shenzhen.aliyuncs.com/file")));
        assertThrows(ImageGenerationHttp.Rejected.class, () -> ImageGenerationHttp.qwenReply(GenerationJson.mapper(4096).readTree("""
                {"output":{"task_id":"different","task_status":"RUNNING"}}
                """), "original"));
    }

    @Test
    void acceptsQwenAiPlatformAndItsObservedAcceleratedResultHost() {
        ConnectionDefinition connection = new ConnectionDefinition(new DefinitionRef("connection", "qwen-ai", "1"),
                "qwen", ImageGenerationRoute.QWEN_PROTOCOL, URI.create("https://maas.qianwenaiapi.com/api/v1"),
                null, ConnectionDefinition.State.ENABLED, Duration.ofSeconds(2), Duration.ofSeconds(10), 65536);
        assertTrue(ImageGenerationRoute.supports(connection, "qwen-image-3.0"));
        assertFalse(ImageGenerationRoute.supports(connection, "qwen4-max"));
        ImageGenerationHttp.Reply reply = ImageGenerationHttp.qwenReply(GenerationJson.mapper(4096).readTree("""
                {"output":{"task_id":"original","task_status":"SUCCEEDED","choices":[{"message":{"content":[
                  {"image":"https://dashscope-a717.oss-accelerate.aliyuncs.com/output.png?signature=hidden"}
                ]}}]},"usage":{"output_image_count":1}}
                """), "original");
        assertNotNull(reply.url());
        assertEquals(1, reply.images());
        assertFalse(ImageGenerationHttp.allowedImage(URI.create("https://some-other-bucket.oss-accelerate.aliyuncs.com/output.png")));
    }
}
