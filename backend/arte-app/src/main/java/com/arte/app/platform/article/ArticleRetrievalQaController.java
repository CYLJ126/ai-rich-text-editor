package com.arte.app.platform.article;

import com.arte.article.contract.ArticleAi.Material;
import com.arte.article.contract.ArticleAi.Submit;
import com.arte.article.transport.ArticleWritingErrors;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.Scope;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

/**
 * Retrieves governed article passages and submits one normal, budgeted article conversation turn.
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/ai")
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.qa-enabled"},
        havingValue = "true")
public class ArticleRetrievalQaController {
    private final ArticleRetrievalQaService questions;

    public ArticleRetrievalQaController(ArticleRetrievalQaService questions) {
        this.questions = questions;
    }

    public record Request(Submit question, List<Scope> workspaceFilters) {
        public Request {
            Objects.requireNonNull(question, "question");
            workspaceFilters = workspaceFilters == null ? List.of() : List.copyOf(workspaceFilters);
            if (question.task() != null || question.selection().material() != Material.NONE || question.collection() != null
                    || !question.references().isEmpty() || Boolean.TRUE.equals(question.usePreferences())) {
                throw new IllegalArgumentException("Invalid retrieval question");
            }
        }
    }

    @RestControllerAdvice(assignableTypes = ArticleRetrievalQaController.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class Errors extends ArticleWritingErrors {
    }

    @PostMapping("/retrieval/submit")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<ArticleRetrievalQaService.Accepted>> submit(Authentication auth, @RequestBody Request body,
                                                @RequestHeader("Idempotency-Key") String key) {
        return questions.submit(auth, body.question(), body.workspaceFilters(), key).map(ResultContext::success);
    }
}
