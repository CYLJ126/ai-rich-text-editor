package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.ActionMessageTemplate.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.exception.CommonException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.arte.core.enums.ResultCodeEnum.AI_INVALID_ACTION_INPUT;

/**
 * 单次解析原模板，插入后的资料不会被再次解释。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 14:00 ✾
 */
public final class ActionTemplateRenderer {

    private static final String OPEN = "{{@";
    private static final String CLOSE = "@}}";
    private static final Pattern VARIABLE_KEY = Pattern.compile("[a-z][a-z0-9_]*\\.[a-z][a-z0-9_]*");

    private ActionTemplateRenderer() {
    }

    public static final class InvalidTemplate extends CommonException {

        private final List<Issue> issues;

        InvalidTemplate(List<Issue> issues) {
            super(AI_INVALID_ACTION_INPUT);
            this.issues = List.copyOf(issues);
        }

        public List<Issue> issues() {
            return issues;
        }
    }

    public static Validation validate(Editor editor, Personal template, Map<String, JsonNode> values) {
        return new Validation(parse(editor, template, required(editor, values, Set.of())).issues());
    }

    static void require(Validation validation) {
        if (!validation.valid()) throw new InvalidTemplate(validation.issues());
    }

    static Compiled compile(Editor editor, Personal template, Map<String, JsonNode> values, Set<String> inputsPresent) {
        var compiled = parse(editor, template, required(editor, values, inputsPresent));
        require(new Validation(compiled.issues()));
        return compiled;
    }

    private static Set<String> required(Editor editor, Map<String, JsonNode> values, Set<String> inputsPresent) {
        if (editor == null) return Set.of();
        var required = new HashSet<String>();
        for (var variable : editor.variables()) {
            var key = variable.presetCondition();
            JsonNode value = key == null ? null : values.get(key);
            boolean active = switch (variable.requiredWhen()) {
                case CONTEXT_ENABLED -> value != null && value.asBoolean();
                case INPUT_PRESENT ->
                        inputsPresent.contains(variable.key()) || value != null && !value.asString().isEmpty();
                case ALWAYS, NEVER -> false;
            };
            if (active) required.add(variable.key());
        }
        return required;
    }

    private static Compiled parse(Editor editor, Personal template, Set<String> required) {
        if (template == null) return new Compiled(List.of(), List.of(), List.of());
        if (editor == null || !editor.languageVersion().equals(template.languageVersion())) {
            return new Compiled(List.of(), List.of(), List.of(new Issue("UNSUPPORTED_LANGUAGE", "messageTemplate.languageVersion",
                    null, null, null, null)));
        }
        if (template.system() == null && template.user() == null) {
            return new Compiled(List.of(), List.of(), List.of(new Issue("EMPTY_OVERRIDE", "messageTemplate", null, null, null, null)));
        }
        var messages = editor.resolve(template.normalized());
        var variables = editor.variables().stream().collect(Collectors.toMap(Variable::key, Function.identity()));
        var issues = new ArrayList<Issue>();
        var system = parseMessage(editor, Role.SYSTEM, messages.system(), variables, required, issues);
        var user = parseMessage(editor, Role.USER, messages.user(), variables, required, issues);
        return new Compiled(system, user, List.copyOf(issues));
    }

    private static List<Part> parseMessage(Editor editor, Role role, String text, Map<String, Variable> variables,
                                           Set<String> required, List<Issue> issues) {
        if (text.isBlank() || text.codePointCount(0, text.length()) > editor.maxCharactersPerMessage()) {
            issues.add(issue(text.isBlank() ? "BLANK_MESSAGE" : "MESSAGE_TOO_LONG", role, null, 0, text.length()));
            return List.of();
        }
        var parts = new ArrayList<Part>();
        var counts = new HashMap<String, Integer>();
        int start = 0;
        int total = 0;
        while (start < text.length()) {
            int open = text.indexOf(OPEN, start);
            if (open < 0) break;
            if (open > start && text.charAt(open - 1) == '\\') {
                parts.add(new Part(text.substring(start, open - 1) + OPEN, null));
                start = open + OPEN.length();
                continue;
            }
            parts.add(new Part(text.substring(start, open), null));
            int close = text.indexOf(CLOSE, open + OPEN.length());
            if (close < 0) {
                issues.add(issue("INVALID_PLACEHOLDER", role, null, open, text.length()));
                return parts;
            }
            start = close + CLOSE.length();
            if (++total > editor.maxPlaceholdersPerMessage()) {
                issues.add(issue("TOO_MANY_PLACEHOLDERS", role, null, open, start));
                return parts;
            }
            String expression = text.substring(open + OPEN.length(), close);
            boolean json = expression.endsWith("|json");
            String key = json ? expression.substring(0, expression.length() - 5) : expression;
            var variable = variables.get(key);
            if (!VARIABLE_KEY.matcher(key).matches()) {
                issues.add(issue("INVALID_PLACEHOLDER", role, null, open, start));
            } else if (variable == null) {
                issues.add(issue("UNKNOWN_VARIABLE", role, key, open, start));
            } else if (!variable.allowedRoles().contains(role)) {
                issues.add(issue("WRONG_ROLE", role, key, open, start));
            } else if ((variable.encoding() == Encoding.JSON) != json) {
                issues.add(issue("WRONG_ENCODING", role, key, open, start));
            } else if (counts.merge(key, 1, Integer::sum) > variable.maxOccurrences()) {
                issues.add(issue("REPEATED_VARIABLE", role, key, open, start));
            } else {
                parts.add(new Part(null, variable));
            }
        }
        parts.add(new Part(text.substring(start), null));
        for (var variable : editor.variables()) {
            if (variable.allowedRoles().equals(Set.of(role)) && !counts.containsKey(variable.key())
                    && (variable.requiredWhen() == RequiredWhen.ALWAYS || required.contains(variable.key()))) {
                issues.add(issue("REQUIRED_VARIABLE", role, variable.key(), null, null));
            }
        }
        return List.copyOf(parts);
    }

    private static Issue issue(String code, Role role, String variable, Integer start, Integer end) {
        return new Issue(code, role == Role.SYSTEM ? "messageTemplate.system" : "messageTemplate.user", role, variable, start, end);
    }

    record Compiled(List<Part> system, List<Part> user, List<Issue> issues) {

        Messages render(Editor editor, Map<String, Object> values) {
            return new Messages(renderRole(system, values) + "\n\n" + editor.fixedSystemSuffix(), renderRole(user, values));
        }

        private static String renderRole(List<Part> parts, Map<String, Object> values) {
            var message = new StringBuilder();
            for (var part : parts) {
                var variable = part.variable();
                if (variable == null) {
                    message.append(part.literal());
                } else {
                    var value = values.getOrDefault(variable.key(), variable.emptyValue());
                    message.append(variable.encoding() == Encoding.JSON ? CanonicalJson.encode(value) : value);
                }
            }
            return message.toString();
        }
    }

    private record Part(String literal, Variable variable) {
    }
}
