package com.arte.article.transport;

import com.arte.ainew.api.orchestrator.AgentRuntime;
import com.arte.article.api.ArticleCommandService;
import com.arte.article.application.*;
import com.arte.article.contract.ArticleContracts;
import com.arte.core.pojo.ResultContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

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

    /**
     * 前端可查询的文章协议版本和已装配能力。
     *
     * @param contractVersion     对外协议版本
     * @param implementationStage 当前应用装配达到的实现阶段
     * @param capabilities        功能名称及其可用状态
     */
    public record Capabilities(String contractVersion, String implementationStage, Map<String, Boolean> capabilities) {
    }

    private final ObjectProvider<ArticleCommandService> commands;
    private final ObjectProvider<ArticleOrganizationController> organization;
    private final ObjectProvider<ArticleCollaborationController> collaboration;
    private final ObjectProvider<ArticleProjectionService> projection;
    private final ObjectProvider<ArticleAiService> ai;
    private final ObjectProvider<ArticleAiController> aiController;
    private final ObjectProvider<ArticleGovernanceService> governance;
    private final ObjectProvider<ArticleAutomationController> automation;
    private final ObjectProvider<AgentRuntime> agents;
    private final ObjectProvider<ArticleTagAdapter> tags;
    private final ObjectProvider<ArticleCanvasService> canvases;
    private final ObjectProvider<ArticleCanvasAiService> canvasAi;

    public ArticleCapabilitiesController(ObjectProvider<ArticleCommandService> commands,
                                         ObjectProvider<ArticleOrganizationController> organization,
                                         ObjectProvider<ArticleCollaborationController> collaboration,
                                         ObjectProvider<ArticleProjectionService> projection, ObjectProvider<ArticleAiService> ai,
                                         ObjectProvider<ArticleGovernanceService> governance,
                                         ObjectProvider<ArticleAutomationController> automation, ObjectProvider<AgentRuntime> agents,
                                         ObjectProvider<ArticleTagAdapter> tags, ObjectProvider<ArticleAiController> aiController,
                                         ObjectProvider<ArticleCanvasService> canvases, ObjectProvider<ArticleCanvasAiService> canvasAi) {
        this.commands = commands;
        this.organization = organization;
        this.collaboration = collaboration;
        this.projection = projection;
        this.ai = ai;
        this.aiController = aiController;
        this.governance = governance;
        this.automation = automation;
        this.agents = agents;
        this.tags = tags;
        this.canvases = canvases;
        this.canvasAi = canvasAi;
    }

    /**
     * 返回当前应用可用的文章能力。
     */
    @GetMapping(ArticleContracts.HTTP_PREFIX + "/capabilities")
    public ResultContext<Capabilities> capabilities() {
        boolean writing = commands.getIfAvailable() != null;
        boolean organized = organization.getIfAvailable() != null;
        boolean collaborative = collaboration.getIfAvailable() != null;
        ArticleProjectionService search = projection.getIfAvailable();
        boolean aiWriting = ai.getIfAvailable() != null;
        var aiSurface = aiController.getIfAvailable();
        boolean governed = governance.getIfAvailable() != null;
        boolean automated = automation.getIfAvailable() != null;
        var canvas = canvases.getIfAvailable();
        return ResultContext.success(new Capabilities(ArticleContracts.SCHEMA_VERSION, governed ? "AC9" : aiWriting ? "AC6" : search != null ? "AC4" : collaborative ? "AC3" : organized ? "AC2" : writing ? "AC1" : "AC0", Map.ofEntries(
                Map.entry("foundation", true), Map.entry("writing", writing), Map.entry("organization", organized),
                Map.entry("keywordSearch", search != null), Map.entry("esProjection", search != null && search.available()),
                Map.entry("semanticSearch", search != null && search.semanticAvailable()), Map.entry("aiWriting", aiWriting),
                Map.entry("aiSharedChat", aiSurface != null && aiSurface.sharedChatAvailable()),
                Map.entry("publication", collaborative), Map.entry("publicTags", tags.getIfAvailable() != null),
                Map.entry("collaboration", collaborative), Map.entry("attachments", collaborative), Map.entry("governance", governed),
                Map.entry("automation", automated), Map.entry("automationAgent", automated && agents.getIfAvailable() != null),
                Map.entry("canvasWriting", canvas != null && canvas.enabled()), Map.entry("canvasHandwriting", canvas != null && canvas.handwritingEnabled()),
                Map.entry("canvasAi", canvasAi.getIfAvailable() != null && canvasAi.getIfAvailable().enabled()),
                Map.entry("canvasAiHistory", canvasAi.getIfAvailable() != null && canvasAi.getIfAvailable().historyAvailable()),
                Map.entry("canvasCopyAcrossWorkspaces", false), Map.entry("canvasPublicPreview", false))));
    }
}
