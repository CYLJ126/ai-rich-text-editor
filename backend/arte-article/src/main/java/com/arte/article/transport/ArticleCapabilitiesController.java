package com.arte.article.transport;

import com.arte.ai.api.orchestrator.AgentRuntime;
import com.arte.article.application.ArticleAiService;
import com.arte.article.application.ArticleCanvasAiService;
import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticleSemanticSearchService;
import com.arte.article.contract.ArticleContracts;
import com.arte.core.pojo.ResultContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 向客户端报告当前可用的文章功能。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@RestController("articleCapabilitiesController")
@PreAuthorize("isAuthenticated()")
public class ArticleCapabilitiesController {
    @org.springframework.beans.factory.annotation.Value("${arte.article.search.chat.enabled:false}")
    private boolean chatRetrievalEnabled;
    @org.springframework.beans.factory.annotation.Value("${arte.article.search.chat.trial-enabled:false}")
    private boolean chatTrialEnabled;
    @org.springframework.beans.factory.annotation.Value("${arte.article.search.chat.auto-enabled:false}")
    private boolean chatAutoEnabled;
    @org.springframework.beans.factory.annotation.Value("${arte.article.search.chat.version-enabled:false}")
    private boolean chatVersionEnabled;
    @org.springframework.beans.factory.annotation.Value("${arte.article.search.chat.chapter-review-enabled:false}")
    private boolean chapterReviewEnabled;

    /**
     * 前端可查询的文章协议版本和已装配能力。
     *
     * @param contractVersion     对外协议版本
     * @param implementationStage 当前应用装配达到的实现阶段
     * @param capabilities        功能名称及其可用状态
     */
    public record Capabilities(String contractVersion, String implementationStage, Map<String, Boolean> capabilities) {
    }

    private final ObjectProvider<ArticleWritingController> writing;
    private final ObjectProvider<ArticleOrganizationController> organization;
    private final ObjectProvider<ArticleCollaborationController> collaboration;
    private final ObjectProvider<ArticleProjectionService> projection;
    private final ObjectProvider<ArticleSemanticSearchService> semanticSearch;
    private final ObjectProvider<ArticleAiService> ai;
    private final ObjectProvider<ArticleAiController> aiController;
    private final ObjectProvider<ArticleGovernanceController> governance;
    private final ObjectProvider<ArticleAutomationController> automation;
    private final ObjectProvider<AgentRuntime> agents;
    private final ObjectProvider<ArticleCanvasController> canvases;
    private final ObjectProvider<ArticleCanvasAiService> canvasAi;

    public ArticleCapabilitiesController(ObjectProvider<ArticleWritingController> writing,
                                         ObjectProvider<ArticleOrganizationController> organization,
                                         ObjectProvider<ArticleCollaborationController> collaboration,
                                         ObjectProvider<ArticleProjectionService> projection,
                                         ObjectProvider<ArticleSemanticSearchService> semanticSearch, ObjectProvider<ArticleAiService> ai,
                                         ObjectProvider<ArticleGovernanceController> governance,
                                         ObjectProvider<ArticleAutomationController> automation, ObjectProvider<AgentRuntime> agents,
                                         ObjectProvider<ArticleAiController> aiController,
                                         ObjectProvider<ArticleCanvasController> canvases, ObjectProvider<ArticleCanvasAiService> canvasAi) {
        this.writing = writing;
        this.organization = organization;
        this.collaboration = collaboration;
        this.projection = projection;
        this.semanticSearch = semanticSearch;
        this.ai = ai;
        this.aiController = aiController;
        this.governance = governance;
        this.automation = automation;
        this.agents = agents;
        this.canvases = canvases;
        this.canvasAi = canvasAi;
    }

    /**
     * 返回当前应用可用的文章能力。
     */
    @GetMapping(ArticleContracts.HTTP_PREFIX + "/capabilities")
    public Mono<ResultContext<Capabilities>> capabilities() {
        return Mono.fromSupplier(this::currentCapabilities);
    }

    private ResultContext<Capabilities> currentCapabilities() {
        boolean writing = this.writing.getIfAvailable() != null;
        boolean organized = organization.getIfAvailable() != null;
        boolean collaborative = collaboration.getIfAvailable() != null;
        ArticleProjectionService search = projection.getIfAvailable();
        ArticleSemanticSearchService semantic = semanticSearch.getIfAvailable();
        boolean aiWriting = ai.getIfAvailable() != null;
        var aiSurface = aiController.getIfAvailable();
        boolean governed = governance.getIfAvailable() != null;
        boolean automated = automation.getIfAvailable() != null;
        var canvas = canvases.getIfAvailable();
        return ResultContext.success(new Capabilities(ArticleContracts.SCHEMA_VERSION, governed ? "AC9" : aiWriting ? "AC6" : search != null ? "AC4" : collaborative ? "AC3" : organized ? "AC2" : writing ? "AC1" : "AC0", Map.ofEntries(
                Map.entry("foundation", true), Map.entry("writing", writing), Map.entry("organization", organized),
                Map.entry("keywordSearch", search != null), Map.entry("esProjection", search != null && search.available()),
                Map.entry("semanticSearch", search != null && semantic != null && semantic.semanticAvailable()), Map.entry("aiWriting", aiWriting),
                Map.entry("chatPassageSearch", chatRetrievalEnabled && aiWriting && semantic != null && semantic.semanticAvailable()),
                Map.entry("chatPassageTrial", chatTrialEnabled && chatRetrievalEnabled && aiWriting && semantic != null && semantic.semanticAvailable()),
                Map.entry("chatArticleAuto", chatAutoEnabled && chatRetrievalEnabled && aiWriting && semantic != null && semantic.semanticAvailable()),
                Map.entry("chatPassageVersions", chatVersionEnabled && chatRetrievalEnabled && aiWriting && semantic != null && semantic.semanticAvailable()),
                Map.entry("aiSharedChat", aiSurface != null && aiSurface.sharedChatAvailable()),
                Map.entry("publication", collaborative), Map.entry("publicTags", organized),
                Map.entry("collaboration", collaborative), Map.entry("attachments", collaborative), Map.entry("governance", governed),
                Map.entry("automation", automated), Map.entry("automationAgent", automated && agents.getIfAvailable() != null),
                Map.entry("chatChapterReview", automated && chapterReviewEnabled),
                Map.entry("canvasWriting", canvas != null && canvas.enabled()), Map.entry("canvasHandwriting", canvas != null && canvas.handwritingEnabled()),
                Map.entry("canvasAi", canvasAi.getIfAvailable() != null && canvasAi.getIfAvailable().enabled()),
                Map.entry("canvasAiHistory", canvasAi.getIfAvailable() != null && canvasAi.getIfAvailable().historyAvailable()),
                Map.entry("canvasCopyAcrossWorkspaces", false), Map.entry("canvasPublicPreview", false))));
    }
}
