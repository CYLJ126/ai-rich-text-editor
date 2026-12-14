package com.arte.article.contract;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.conversation.ConversationList;
import com.arte.ai.pojo.entry.ChatCommands;
import com.arte.article.contract.ArticleWriting.Target;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import java.util.Objects;

/**
 * Article-scoped commands and queries for the shared conversation directory.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 21:12 ✾
 */
public final class ArticleChatDirectory {

    private ArticleChatDirectory() {
    }

    public record Create(Target target, String title, ChatCommands.Settings settings) {
        public Create {
            Objects.requireNonNull(target);
            title = title == null ? "" : title.strip();
            ContractChecks.text(title, "title", 256);
            Objects.requireNonNull(settings);
        }
    }

    public record Window(Target target, ConversationList.WindowQuery window, String title,
                         @JsonSetter(nulls = Nulls.AS_EMPTY) boolean workspace) {
        public Window(Target target, ConversationList.WindowQuery window, String title) {
            this(target, window, title, false);
        }

        public Window {
            Objects.requireNonNull(target);
            Objects.requireNonNull(window);
            title = filter(title);
        }
    }

    public record Page(Target target, ConversationList.Query page, String title,
                       @JsonSetter(nulls = Nulls.AS_EMPTY) boolean workspace) {
        public Page(Target target, ConversationList.Query page, String title) {
            this(target, page, title, false);
        }

        public Page {
            Objects.requireNonNull(target);
            Objects.requireNonNull(page);
            title = filter(title);
        }
    }

    private static String filter(String title) {
        String value = title == null ? "" : title.strip();
        ContractChecks.require(value.length() <= 256, "Title filter too long");
        return value;
    }
}
