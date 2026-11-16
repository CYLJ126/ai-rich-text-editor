package com.arte.ainew.api.entry;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Set;

/**
 * 发布任务的消息模板契约及个人覆盖。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 14:00 ✾
 */
public final class ActionMessageTemplate {

    public static final String VERSION = "1";
    public static final int MAX_CHARACTERS = 8192;
    public static final int MAX_PLACEHOLDERS = 64;

    private ActionMessageTemplate() {
    }

    public enum Mode {INHERIT, OVERRIDE}

    public enum Role {SYSTEM, USER}

    public enum Encoding {TEXT, JSON}

    public enum RequiredWhen {ALWAYS, NEVER, CONTEXT_ENABLED, INPUT_PRESENT}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Personal(String languageVersion, String system, String user) {
        public Personal normalized() {
            return new Personal(languageVersion, normalize(system), normalize(user));
        }

        private static String normalize(String value) {
            return value == null ? null : value.replace("\r\n", "\n");
        }
    }

    public record Messages(String system, String user) {
        public String forRole(Role role) {
            return role == Role.SYSTEM ? system : user;
        }
    }

    public record Variable(String key, String label, String description, String valueType,
                           Set<Role> allowedRoles, Encoding encoding, RequiredWhen requiredWhen,
                           Object emptyValue, int maxOccurrences,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String presetCondition) {
        public Variable(String key, String label, String description, String valueType, Set<Role> allowedRoles,
                        Encoding encoding, RequiredWhen requiredWhen, Object emptyValue, int maxOccurrences) {
            this(key, label, description, valueType, allowedRoles, encoding, requiredWhen, emptyValue, maxOccurrences, null);
        }

        public Variable {
            allowedRoles = Set.copyOf(allowedRoles);
        }
    }

    public record Editor(String languageVersion, List<Role> editableRoles, Messages defaultMessages,
                         String fixedSystemSuffix, List<Variable> variables, int maxCharactersPerMessage,
                         int maxPlaceholdersPerMessage) {
        public Editor(Messages messages, String suffix, List<Variable> variables) {
            this(VERSION, List.of(Role.SYSTEM, Role.USER), messages, suffix, variables, MAX_CHARACTERS, MAX_PLACEHOLDERS);
        }

        public Editor {
            editableRoles = List.copyOf(editableRoles);
            variables = List.copyOf(variables);
        }

        public Messages resolve(Personal template) {
            return new Messages(template.system() == null ? defaultMessages.system() : template.system(),
                    template.user() == null ? defaultMessages.user() : template.user());
        }
    }

    public record Issue(String code, String field, Role role, String variable, Integer start, Integer end) {
    }

    public record Validation(boolean valid, List<Issue> issues) {
        public Validation(List<Issue> issues) {
            this(issues.isEmpty(), List.copyOf(issues));
        }
    }
}
