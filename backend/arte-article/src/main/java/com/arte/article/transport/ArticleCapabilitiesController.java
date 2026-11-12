package com.arte.article.transport;

import com.arte.article.api.ArticleCommandService;
import com.arte.article.application.ArticleAiService;
import com.arte.article.application.ArticleCollaborationService;
import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.application.ArticleProjectionService;
import com.arte.article.contract.ArticleContracts;
import com.arte.core.pojo.ResultContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 文章能力相关接口控制器
 * <p>
 * 仅声明本构建已实现的能力，不探测私有文章，不假设 AI 或数据库已经就绪。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@RestController("articleCapabilitiesController")
@PreAuthorize("isAuthenticated()")
public class ArticleCapabilitiesController {

    public record Capabilities(String contractVersion, String implementationStage, Map<String, Boolean> capabilities) {
    }

    private final ObjectProvider<ArticleCommandService> commands;
    private final ObjectProvider<ArticleOrganizationService> organization;
    private final ObjectProvider<ArticleCollaborationService> collaboration;
    private final ObjectProvider<ArticleProjectionService> projection;
    private final ObjectProvider<ArticleAiService> ai;

    public ArticleCapabilitiesController(ObjectProvider<ArticleCommandService> commands,
                                         ObjectProvider<ArticleOrganizationService> organization,
                                         ObjectProvider<ArticleCollaborationService> collaboration,
                                         ObjectProvider<ArticleProjectionService> projection, ObjectProvider<ArticleAiService> ai) {
        this.commands = commands;
        this.organization = organization;
        this.collaboration = collaboration;
        this.projection = projection;
        this.ai = ai;
    }

    @GetMapping(ArticleContracts.HTTP_PREFIX + "/capabilities")
    public ResultContext<Capabilities> capabilities() {
        boolean writing = commands.getIfAvailable() != null;
        boolean organized = organization.getIfAvailable() != null;
        boolean collaborative = collaboration.getIfAvailable() != null;
        ArticleProjectionService search = projection.getIfAvailable();
        boolean aiWriting = ai.getIfAvailable() != null;
        return ResultContext.success(new Capabilities(ArticleContracts.SCHEMA_VERSION, aiWriting ? "AC6" : search != null ? "AC4" : collaborative ? "AC3" : organized ? "AC2" : writing ? "AC1" : "AC0", Map.of(
                "foundation", true, "writing", writing, "organization", organized, "keywordSearch", search != null, "esProjection", search != null && search.available(),
                "semanticSearch", false, "aiWriting", aiWriting, "publication", collaborative, "collaboration", collaborative, "attachments", collaborative)));
    }
}
