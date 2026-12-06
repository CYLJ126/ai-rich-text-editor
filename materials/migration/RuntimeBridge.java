import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.CommandScope;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public class RuntimeBridge {
    private static final JsonMapper WIRE = JsonMapper.builder().build();
    private static final ArticleDocumentCodec CODEC = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true);
    private static final PlatformJson PLATFORM = new PlatformJson();

    public static void main(String[] args) throws Exception {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line; (line = input.readLine()) != null; ) {
                try {
                    System.out.println(WIRE.writeValueAsString(handle(WIRE.readTree(line))));
                } catch (ArticleFailure failure) {
                    var issue = failure.documentIssue();
                    System.out.println(WIRE.writeValueAsString(Map.of("error", failure.code().name(),
                            "path", issue == null ? List.of() : issue.path(),
                            "reason", issue == null ? failure.getMessage() : issue.reason())));
                } catch (IllegalArgumentException failure) {
                    String message = failure.getMessage();
                    String reason = message != null && List.of("summary too long", "invalid article type", "invalid cover",
                            "multiple article covers").contains(message) ? message : "Invalid input for current runtime";
                    System.out.println(WIRE.writeValueAsString(Map.of("error", "INVALID_ARGUMENT", "reason", reason)));
                }
            }
        }
    }

    private static Map<String, ?> handle(JsonNode request) {
        return switch (required(request, "op")) {
            case "document" -> document(request);
            case "password" -> Map.of("hash", new BCryptPasswordEncoder().encode(required(request, "password")));
            case "acl" -> acl(request);
            case "grant" -> grant(request);
            default -> throw new IllegalArgumentException("Unknown operation");
        };
    }

    private static Map<String, ?> document(JsonNode request) {
        String schema = request.path("canvas").asBoolean()
                ? ArticleContracts.CANVAS_SCHEMA_VERSION : ArticleContracts.SCHEMA_VERSION;
        var input = new ArticleContracts.DocumentInput(schema, WIRE.writeValueAsString(request.required("document")));
        var result = CODEC.validate(input);
        var metadata = new Metadata(nullable(request, "summary"), nullable(request, "cover"),
                nullable(request, "articleType"), null);
        return Map.of("schema", result.schemaVersion(), "digest", result.digest(), "json", result.json(),
                "plainText", result.plainText(), "digestVersion", ArticleDocumentCodec.DIGEST_VERSION,
                "converterVersion", ArticleDocumentCodec.CONVERTER_VERSION,
                "metadata", ArticleDocumentCodec.writeRevisionMetadata(required(request, "title"), metadata));
    }

    private static Map<String, ?> acl(JsonNode request) {
        var resource = resource(request);
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, resource.tenantId(),
                required(request, "workspace"));
        var access = new ResourceAccess(resource, ownership, ResourceVisibilityEnum.EXPLICIT, 0);
        String payload = PLATFORM.write(access);
        if (!PLATFORM.read(payload, ResourceAccess.class).equals(access)) {
            throw new IllegalStateException("ACL serialization did not round trip");
        }
        return Map.of("key", PlatformJson.resourceKey(resource), "payload", payload,
                "ownerActions", DefaultResourceAccessService.initialActions(resource.type()).stream()
                        .map(Action::value).sorted().toList());
    }

    private static Map<String, ?> grant(JsonNode request) {
        var resource = resource(request);
        var target = new GrantTarget.Subject(required(request, "subject"),
                new CommandScope(resource.tenantId(), required(request, "workspace")),
                request.required("generation").asLong());
        var grant = new ResourceGrant(required(request, "id"), resource, target, new Action(required(request, "action")),
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.valueOf(required(request, "source")),
                required(request, "operation"), required(request, "issuer"), Instant.parse(required(request, "at")), 0);
        String payload = PLATFORM.write(grant);
        if (!PLATFORM.read(payload, ResourceGrant.class).equals(grant)) {
            throw new IllegalStateException("Grant serialization did not round trip");
        }
        return Map.of("id", grant.id(), "key", PlatformJson.resourceKey(resource), "payload", payload,
                "digest", PlatformJson.resourceGrantSourceKey(grant));
    }

    private static ResourceRef resource(JsonNode request) {
        return new ResourceRef(required(request, "tenant"), new ResourceType(required(request, "type")), required(request, "resource"));
    }

    private static String required(JsonNode request, String field) {
        String value = nullable(request, field);
        if (value == null) throw new IllegalArgumentException("Missing value");
        return value;
    }

    private static String nullable(JsonNode request, String field) {
        var node = request.get(field);
        return node == null || node.isNull() ? null : node.asString();
    }
}
