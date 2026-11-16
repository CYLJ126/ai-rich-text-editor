package com.arte.ainew.application.support;

import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.context.ContextSnapshot.Fragment;
import com.arte.ainew.pojo.context.ContextSnapshot.Origin;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.enums.ResultCodeEnum;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

/**
 * Action 消息输入处理及验证
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public final class ActionMessageInputs {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ActionMessageInputs() {
    }

    public static String userText(List<Fragment> fragments, String preference, String instruction) {
        return CanonicalJson.encode(CanonicalJson.fields("target", single(fragments, Origin.TARGET),
                "before", single(fragments, Origin.BEFORE), "after", single(fragments, Origin.AFTER),
                "references", fragments.stream().filter(value -> value.origin() == Origin.USER_SELECTED).map(ActionMessageInputs::source).toList(),
                "preference", preference, "instruction", instruction));
    }

    static void verify(ContextSnapshot snapshot, ChatMessage message) {
        if (snapshot.fragments().stream().filter(fragment -> fragment.origin() == Origin.TARGET).count() != 1
                || message.content().size() != 1 || !(message.content().getFirst() instanceof ChatMessage.Text text)) {
            throw invalid();
        }
        try {
            var tree = JSON.readTree(text.text());
            var preference = tree.path("preference");
            var instruction = tree.path("instruction");
            if (!preference.isString() || !instruction.isString()
                    || !text.text().equals(userText(snapshot.fragments(), preference.asString(), instruction.asString()))) {
                throw invalid();
            }
        } catch (JacksonException error) {
            throw invalid();
        }
    }

    static void verifyTemplate(ContextSnapshot snapshot, ChatMessage message) {
        if (snapshot.fragments().stream().filter(fragment -> fragment.origin() == Origin.TARGET).count() != 1
                || message.content().size() != 1 || !(message.content().getFirst() instanceof ChatMessage.Text text)
                || snapshot.fragments().stream().anyMatch(fragment -> !text.text().contains(CanonicalJson.encode(source(fragment))))) {
            throw invalid();
        }
    }

    public static Map<String, Object> source(Fragment fragment) {
        return CanonicalJson.fields("citationId", fragment.source().citationId(), "text", fragment.text());
    }

    private static Map<String, Object> single(List<Fragment> fragments, Origin origin) {
        var matches = fragments.stream().filter(fragment -> fragment.origin() == origin).toList();
        if (matches.size() > 1) throw invalid();
        return matches.isEmpty() ? null : source(matches.getFirst());
    }

    private static AdmissionException invalid() {
        return new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
    }
}
