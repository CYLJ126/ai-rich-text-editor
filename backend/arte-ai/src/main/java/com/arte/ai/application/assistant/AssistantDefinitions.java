package com.arte.ai.application.assistant;

import com.arte.ai.pojo.assistant.Assistants.Content;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.arte.core.enums.platform.PlatformErrorCodeEnum.INVALID_ARGUMENT;

/**
 * 供助手发布、执行与试用共用的内容校验和摘要规则。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 09:22 ✾
 */
public final class AssistantDefinitions {
    public static final String RECEIPT_SCHEMA = "assistant:receipt:v1";

    private AssistantDefinitions() {
    }

    public static String contentDigest(Content content) {
        return DefaultCommandExecutor.digest(contentFields(content));
    }

    public static List<String> contentFields(Content content) {
        var values = new ArrayList<>(List.of(content.displayName(), content.description(), content.systemInstruction(), content.expectedOutput()));
        values.addAll(content.examplePrompts());
        return values;
    }

    public static void requireValidDraft(Content content) {
        validate(content, false);
    }

    public static void requireComplete(Content content) {
        validate(content, true);
    }

    private static void validate(Content content, boolean complete) {
        check(content != null, INVALID_ARGUMENT);
        text(content.displayName(), 80, complete);
        text(content.description(), 500, complete);
        text(content.expectedOutput(), 1000, complete);
        check(content.systemInstruction().getBytes(StandardCharsets.UTF_8).length <= 8192
                && (!complete || !content.systemInstruction().isEmpty()), INVALID_ARGUMENT);
        check(content.examplePrompts().size() <= 5 && (!complete || !content.examplePrompts().isEmpty()), INVALID_ARGUMENT);
        content.examplePrompts().forEach(value -> text(value, 500, complete));
    }

    private static void text(String text, int max, boolean required) {
        check(text.codePointCount(0, text.length()) <= max && (!required || !text.isEmpty()), INVALID_ARGUMENT);
    }

    public static void requireId(String id) {
        check(id != null && id.length() == 36, INVALID_ARGUMENT);
        try {
            check(UUID.fromString(id).toString().equals(id), INVALID_ARGUMENT);
        } catch (IllegalArgumentException exception) {
            throw error(INVALID_ARGUMENT);
        }
    }

    public static long parseVersion(String version) {
        try {
            long value = Long.parseLong(version);
            check(Long.toString(value).equals(version), INVALID_ARGUMENT);
            return value;
        } catch (NumberFormatException exception) {
            throw error(INVALID_ARGUMENT);
        }
    }

    private static void check(boolean condition, PlatformErrorCodeEnum code) {
        if (!condition) throw error(code);
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "assistant-management");
    }
}
