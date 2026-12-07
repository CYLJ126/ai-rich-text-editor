package com.arte.app.platform.article;

import com.arte.article.application.ArticleAiService;
import com.arte.article.contract.ArticleAi.Operation;
import com.arte.article.contract.ArticleAi.Submit;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.transport.ArticleWritingErrors;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

@RestController
@RequestMapping(HTTP_PREFIX + "/ai/eval-output-cap")
@ConditionalOnProperty(name="arte.eval.frozen-output-cap.enabled", havingValue="true")
@PreAuthorize("isAuthenticated()")
public class FrozenOutputCapController {
    private final ArticleActorResolver actors;
    private final ArticleAiService ai;
    private final Map<String, ReplayCase> allowed;

    public FrozenOutputCapController(ArticleActorResolver actors, ArticleAiService ai, JsonMapper mapper,
                                     @Value("${arte.eval.frozen-output-cap.file}") String file) throws Exception {
        this.actors = actors;
        this.ai = ai;
        this.allowed = mapper.readValue(Files.readString(Path.of(file)), mapper.getTypeFactory()
                .constructMapType(Map.class, String.class, ReplayCase.class));
    }

    record ReplayCase(String subjectId, Submit request, List<ResourceVersionRef> references) {}
    record Replay(String caseId, String conversationId) {}

    @RestControllerAdvice(assignableTypes = FrozenOutputCapController.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class Errors extends ArticleWritingErrors {}

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> replay(Authentication auth, @RequestBody Replay request,
                                                  @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth).flatMap(actor -> {
            ReplayCase test = allowed.get(request.caseId());
            if (test == null || !test.subjectId().equals(actor.principal().subjectId())) {
                return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
            }
            var old = test.request();
            var submit = new Submit(old.target(), request.conversationId(), 0L, null, old.text(), old.selection(),
                    List.of(), old.capability(), old.binding(), old.budgetRef(), old.maxInputTokens(), old.generation(),
                    old.timeoutSeconds(), null, false);
            return ai.submitRetrieved(actor, auth, submit, key, test.references()).map(ResultContext::success);
        });
    }
}
