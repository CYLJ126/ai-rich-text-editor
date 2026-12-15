package com.arte.app.platform.article;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.context.ChatMaterialPreparation;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.article.application.ArticlePassageRetrieval;
import com.arte.core.pojo.PageParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** 只用当前会话上一次已授权的用户文字补足短追问。 */
@Service
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.enabled",
        "arte.article.search.chat.follow-up-rewrite"}, havingValue = "true")
public final class ArticleChatQueryRewriter {
    private final ConversationService conversations;

    public ArticleChatQueryRewriter(ConversationService conversations) {
        this.conversations = conversations;
    }

    Mono<String> rewrite(String question, ChatMaterialPreparation prepared, ExecutionContext context) {
        if (prepared == null || !prepared.usesHistory() || !ArticlePassageRetrieval.isFollowUp(question)) return Mono.just(question);
        String conversation = prepared.conversationId();
        long version = prepared.conversationVersion();
        return conversations.turns(conversation, version, page(1), context).flatMap(first -> {
                    if (first.total() < 2) return Mono.just(first);
                    return conversations.turns(conversation, version, page(first.total()), context);
                }).flatMap(result -> Mono.justOrEmpty(result.records().stream().findFirst()))
                .flatMap(turn -> Mono.justOrEmpty(turn.userMessage().content().stream()
                        .filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast).findFirst()))
                .map(previous -> ArticlePassageRetrieval.rewriteFollowUp(question, previous.text()))
                .defaultIfEmpty(question);
    }

    private static PageParam page(long number) {
        PageParam page = new PageParam();
        page.setCurrent(number);
        page.setSize(1L);
        return page;
    }
}
