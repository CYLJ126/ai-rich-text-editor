package com.arte.article.transport;

import com.arte.article.application.ArticleCanvasAiService;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

/**
 * 私有画布 AI 接口，调用者身份只由认证边界提供。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/canvases/ai")
@PreAuthorize("isAuthenticated()")
public class ArticleCanvasAiController {
    private final ArticleCanvasAiService service;
    private final ArticleActorResolver actors;

    public ArticleCanvasAiController(ArticleCanvasAiService service, ArticleActorResolver actors) {
        this.service = service;
        this.actors = actors;
    }

    @ModelAttribute
    void privateResponse(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @PostMapping("/tasks")
    public Mono<? extends ResultContext<?>> tasks(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.tasks(actor, auth, input.target()))
                .map(ResultContext::success);
    }

    @PostMapping("/prepare")
    public Mono<? extends ResultContext<?>> prepare(Authentication auth, @RequestBody ArticleCanvasAi.Prepare input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.prepare(actor, auth, input))
                .map(ResultContext::success);
    }

    @PostMapping("/materials")
    public Mono<? extends ResultContext<?>> materials(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.materials(actor, input))
                .map(ResultContext::success);
    }

    @PostMapping("/selection")
    public Mono<? extends ResultContext<?>> selection(Authentication auth, @RequestBody ArticleCanvasAi.Options input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.selection(actor, input))
                .map(ResultContext::success);
    }

    @PostMapping("/reference")
    public Mono<? extends ResultContext<?>> reference(Authentication auth, @RequestBody ArticleCanvasAi.Reference input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.reference(actor, auth, input))
                .map(ResultContext::success);
    }

    @PostMapping("/adoptionReceipt")
    public Mono<? extends ResultContext<?>> adoptionReceipt(Authentication auth, @RequestBody ArticleCanvasAi.AdoptionQuery input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.adoptionReceipt(actor, input))
                .map(ResultContext::success);
    }

    @PostMapping("/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<? extends ResultContext<?>> submit(Authentication auth, @RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Submit input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.submit(actor, input, key))
                .map(ResultContext::success);
    }

    @PostMapping("/threads")
    public Mono<? extends ResultContext<?>> threads(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.threads(actor, input))
                .map(ResultContext::success);
    }

    @PostMapping("/turns")
    public Mono<? extends ResultContext<?>> turns(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.turns(actor, input))
                .map(ResultContext::success);
    }

    @PostMapping({"/receipt", "/resume"})
    public Mono<? extends ResultContext<?>> receipt(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.receipt(actor, auth, input))
                .map(ResultContext::success);
    }

    @PostMapping("/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<? extends ResultContext<?>> cancel(Authentication auth, @RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Cancel input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.cancel(actor, input, key))
                .map(ResultContext::success);
    }

    @PostMapping("/candidate")
    public Mono<? extends ResultContext<?>> candidate(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.candidate(actor, input))
                .map(ResultContext::success);
    }

    @PostMapping("/adopt")
    public Mono<? extends ResultContext<?>> adopt(Authentication auth, @RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Adopt input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.adopt(actor, input, key))
                .map(ResultContext::success);
    }

    @PostMapping("/undo")
    public Mono<? extends ResultContext<?>> undo(Authentication auth, @RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Undo input) {
        return actors.resolve(auth)
                .flatMap(actor -> service.undo(actor, input, key))
                .map(ResultContext::success);
    }
}
