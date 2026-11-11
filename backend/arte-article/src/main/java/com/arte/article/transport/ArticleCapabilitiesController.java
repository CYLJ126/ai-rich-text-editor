package com.arte.article.transport;

import com.arte.article.contract.ArticleContracts;
import com.arte.core.pojo.ResultContext;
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

    @GetMapping(ArticleContracts.HTTP_PREFIX + "/capabilities")
    public ResultContext<Capabilities> capabilities() {
        return ResultContext.success(new Capabilities(ArticleContracts.SCHEMA_VERSION, "AC0", Map.of(
                "foundation", true, "writing", false, "keywordSearch", false, "esProjection", false,
                "semanticSearch", false, "aiWriting", false, "publication", false)));
    }
}
