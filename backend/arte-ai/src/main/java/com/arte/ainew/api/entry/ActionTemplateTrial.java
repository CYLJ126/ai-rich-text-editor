package com.arte.ainew.api.entry;

import com.arte.ainew.api.entry.ActionConfigurations.RevisionRef;
import com.arte.ainew.api.entry.PreparedActionService.Preview;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.core.pojo.reference.DefinitionRef;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * 配置试跑与正式业务动作分别登记、受理和读取。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 14:00 ✾
 */
public final class ActionTemplateTrial {

    private ActionTemplateTrial() {
    }

    public enum Kind {SYSTEM_DEFAULT, PERSONAL, DRAFT}

    public record Variant(Kind kind, DefinitionRef definitionRef, String presetId, String presetRevision,
                          Map<String, JsonNode> overrides, ActionMessageTemplate.Personal messageTemplate) {
        public RevisionRef revision() {
            return presetId == null && presetRevision == null ? null : new RevisionRef(presetId, presetRevision);
        }
    }

    public record Options(Variant variant, boolean compareWithDefault, String instruction,
                          DefinitionRef capability, DefinitionRef binding, String budgetRef,
                          long maxInputTokens, int maxOutputTokens, int timeoutSeconds) {
    }

    public record Message(String role, String text) {
    }

    public record Candidate(Preview preview, String variantDigest, List<Message> messages,
                            Map<String, Object> variables) {
    }

    public record Source(String kind, String title, String version, String range) {
    }

    public record Comparison(Candidate candidate, Candidate baseline, Money maximumFee, Source source) {
        public Comparison(Candidate candidate, Candidate baseline, Money maximumFee) {
            this(candidate, baseline, maximumFee, null);
        }

        public Comparison withSource(Source value) {
            return new Comparison(candidate, baseline, maximumFee, value);
        }
    }

    public record Result(boolean resultAccessible, PreparedActionService.Result output, Invocation.State state,
                         ExecutionError error, Money maximumFee, Money actualFee, String settlementState,
                         String rawResult, String originalText) {
    }
}
