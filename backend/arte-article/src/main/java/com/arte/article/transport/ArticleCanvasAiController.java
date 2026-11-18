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
public final class ArticleCanvasAiController {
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
        return service.tasks(actors.currentActor(), auth, input.target()).map(ResultContext::success);
    }

    @PostMapping("/prepare")
    public Mono<? extends ResultContext<?>> prepare(Authentication auth, @RequestBody ArticleCanvasAi.Prepare input) {
        return service.prepare(actors.currentActor(), auth, input).map(ResultContext::success);
    }

    @PostMapping("/materials")
    public Mono<? extends ResultContext<?>> materials(@RequestBody ArticleCanvasAi.Query input) {
        return service.materials(actors.currentActor(), input).map(ResultContext::success);
    }

    @PostMapping("/selection")
    public Mono<? extends ResultContext<?>> selection(@RequestBody ArticleCanvasAi.Options input) {
        return service.selection(actors.currentActor(), input).map(ResultContext::success);
    }

    @PostMapping("/reference")
    public Mono<? extends ResultContext<?>> reference(Authentication auth, @RequestBody ArticleCanvasAi.Reference input) {
        return service.reference(actors.currentActor(), auth, input).map(ResultContext::success);
    }

    @PostMapping("/adoptionReceipt")
    public Mono<? extends ResultContext<?>> adoptionReceipt(@RequestBody ArticleCanvasAi.AdoptionQuery input) {
        return service.adoptionReceipt(actors.currentActor(), input).map(ResultContext::success);
    }

    @PostMapping("/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<? extends ResultContext<?>> submit(@RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Submit input) {
        return service.submit(actors.currentActor(), input, key).map(ResultContext::success);
    }

    @PostMapping("/threads")
    public Mono<? extends ResultContext<?>> threads(@RequestBody ArticleCanvasAi.Query input) {
        return service.threads(actors.currentActor(), input).map(ResultContext::success);
    }

    @PostMapping("/turns")
    public Mono<? extends ResultContext<?>> turns(@RequestBody ArticleCanvasAi.Query input) {
        return service.turns(actors.currentActor(), input).map(ResultContext::success);
    }

    @PostMapping({"/receipt", "/resume"})
    public Mono<? extends ResultContext<?>> receipt(Authentication auth, @RequestBody ArticleCanvasAi.Query input) {
        return service.receipt(actors.currentActor(), auth, input).map(ResultContext::success);
    }

    @PostMapping("/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<? extends ResultContext<?>> cancel(@RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Cancel input) {
        return service.cancel(actors.currentActor(), input, key).map(ResultContext::success);
    }

    @PostMapping("/candidate")
    public Mono<? extends ResultContext<?>> candidate(@RequestBody ArticleCanvasAi.Query input) {
        return service.candidate(actors.currentActor(), input).map(ResultContext::success);
    }

    @PostMapping("/adopt")
    public Mono<? extends ResultContext<?>> adopt(@RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Adopt input) {
        return service.adopt(actors.currentActor(), input, key).map(ResultContext::success);
    }

    @PostMapping("/undo")
    public Mono<? extends ResultContext<?>> undo(@RequestHeader("Idempotency-Key") String key, @RequestBody ArticleCanvasAi.Undo input) {
        return service.undo(actors.currentActor(), input, key).map(ResultContext::success);
    }
}
