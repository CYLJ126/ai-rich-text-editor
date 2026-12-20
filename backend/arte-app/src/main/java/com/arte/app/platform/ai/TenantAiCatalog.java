package com.arte.app.platform.ai;

import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.arte.app.platform.ai.AiControlData.Catalog;

/** Tenant directory snapshot and the current workspace audience of each exact plan version. */
public final class TenantAiCatalog {
    private TenantAiCatalog() {
    }

    public record Audience(boolean allWorkspaces, List<String> workspaceIds) {
        public Audience {
            workspaceIds = List.copyOf(workspaceIds);
            if (workspaceIds.size() > 100 || allWorkspaces && !workspaceIds.isEmpty()) {
                throw new IllegalArgumentException("Invalid model plan workspace audience");
            }
            workspaceIds.forEach(id -> PlatformChecks.id(id, "workspaceId"));
            if (new HashSet<>(workspaceIds).size() != workspaceIds.size()) {
                throw new IllegalArgumentException("Duplicate workspace");
            }
            workspaceIds = workspaceIds.stream().sorted().toList();
        }

        public boolean allows(String workspaceId) {
            return allWorkspaces || workspaceIds.contains(workspaceId);
        }
    }

    public record LegacySource(String workspaceId, DefinitionRef sourceBinding, DefinitionRef originalPlan,
                               DefinitionRef originalConnection, DefinitionRef originalRate, boolean continuesRate, String approvalReference) {
        public LegacySource {
            PlatformChecks.id(workspaceId, "workspaceId");
            Objects.requireNonNull(sourceBinding).requireType("binding");
            Objects.requireNonNull(originalPlan).requireType("model-plan");
            Objects.requireNonNull(originalConnection).requireType("connection");
            Objects.requireNonNull(originalRate).requireType("rate");
            PlatformChecks.id(approvalReference, "approvalReference");
        }
    }

    public record PlanAudience(DefinitionRef planRef, Audience audience,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               LegacySource legacySource) {
        public PlanAudience(DefinitionRef planRef, Audience audience) {
            this(planRef, audience, null);
        }

        public PlanAudience {
            Objects.requireNonNull(planRef).requireType("model-plan");
            Objects.requireNonNull(audience);
            if (legacySource != null && legacySource.continuesRate() && (audience.allWorkspaces()
                    || !List.of(legacySource.workspaceId()).containsAll(audience.workspaceIds()))) {
                throw new IllegalArgumentException("Legacy rate adoption is limited to its approved workspace");
            }
        }
    }

    public record State(Catalog catalog, List<PlanAudience> audiences) {
        public State {
            Objects.requireNonNull(catalog);
            audiences = List.copyOf(audiences);
            var planRefs = new HashSet<>(catalog.reviewedPlans().stream().map(ReviewedModelPlan::planRef).toList());
            for (var entry : audiences) {
                if (!planRefs.remove(entry.planRef())) {
                    throw new IllegalArgumentException("Invalid or duplicate model plan workspace audience");
                }
            }
            if (!planRefs.isEmpty()) {
                throw new IllegalArgumentException("Missing model plan workspace audience");
            }
        }

        public static State empty() {
            return new State(Catalog.empty(), List.of());
        }

        public boolean allows(DefinitionRef planRef, String workspaceId) {
            return audiences.stream().anyMatch(entry -> entry.planRef().equals(planRef) && entry.audience().allows(workspaceId));
        }

        Catalog forWorkspace(String workspaceId) {
            var plans = catalog.reviewedPlans().stream().filter(plan -> allows(plan.planRef(), workspaceId)).toList();
            var connectionRefs = plans.stream().map(ReviewedModelPlan::connection).collect(Collectors.toSet());
            var connections = catalog.connections().stream().filter(connection -> connectionRefs.contains(connection.definition())).toList();
            var connectionIds = connections.stream().map(connection -> connection.definition().id()).collect(Collectors.toSet());
            var disabledConnections = catalog.disabledConnections().stream().filter(connectionIds::contains).collect(Collectors.toSet());
            var disabledPlans = plans.stream().map(ReviewedModelPlan::planRef).filter(catalog.disabledModelPlans()::contains).collect(Collectors.toSet());
            var disabledVersions = catalog.disabledConnectionVersions().stream().filter(connectionRefs::contains).collect(Collectors.toSet());
            var enabledVersions = catalog.enabledConnectionVersions().stream().filter(connectionRefs::contains).collect(Collectors.toSet());
            var rateRefs = plans.stream().map(ReviewedModelPlan::rate).collect(Collectors.toSet());
            var rates = catalog.rates().stream().filter(rate -> rateRefs.contains(rate.definition())).toList();
            return new Catalog(List.of(), List.of(), connections, rates, List.of(), List.of(), catalog.defaults(),
                    disabledConnections, plans, disabledPlans, disabledVersions, enabledVersions);
        }

        State withCatalog(Catalog next) {
            return new State(next, audiences);
        }

        State withAudience(Catalog next, DefinitionRef planRef, Audience audience) {
            var legacy = audiences.stream().filter(entry -> entry.planRef().equals(planRef)).findFirst()
                    .map(PlanAudience::legacySource).orElse(null);
            return withAudience(next, new PlanAudience(planRef, audience, legacy));
        }

        State withAudience(Catalog next, PlanAudience entry) {
            var entries = new ArrayList<>(audiences.stream().filter(previous -> !previous.planRef().equals(entry.planRef())).toList());
            entries.add(entry);
            return new State(next, entries);
        }
    }

    public record View(String tenantId, long version, State state, boolean adoptionEnabled) {
        public View {
            PlatformChecks.id(tenantId, "tenantId");
            Objects.requireNonNull(state);
        }

        public AiControlData.CatalogView catalogView() {
            return new AiControlData.CatalogView(version, version == 0 ? null : state.catalog());
        }
    }

    static String versionSuffix(String tenantId) {
        return "-t-" + DefaultCommandExecutor.digest(List.of("tenant-ai-catalog", tenantId));
    }

    static boolean tenantPlan(DefinitionRef planRef) {
        return tenantReference(planRef);
    }

    static boolean tenantReference(DefinitionRef ref) {
        return ref.version().matches("v[1-9][0-9]*-t-[0-9a-f]{64}");
    }
}
