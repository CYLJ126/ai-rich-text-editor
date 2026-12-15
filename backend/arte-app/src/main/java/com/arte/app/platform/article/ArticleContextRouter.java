package com.arte.app.platform.article;

import com.arte.ai.application.entry.ArticleQuestionClassifier.Intent;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.article.application.ArticleAiContextAdapter.ChatPassages;

/** 将受信判别结果路由到现有正式稿取材入口。 */
final class ArticleContextRouter {
    ResourceSelection select(Intent intent, ResourceSelection article) {
        String range = switch (intent) {
            case FACT -> ChatPassages.DISCOVER;
            case OVERVIEW -> "@md1:overview";
            case REVIEW -> "@md1:whole";
            case UNCERTAIN -> null;
        };
        return range == null ? null : new ResourceSelection(article.resourceType(), article.resourceId(), article.version(),
                null, null, range, null);
    }
}
