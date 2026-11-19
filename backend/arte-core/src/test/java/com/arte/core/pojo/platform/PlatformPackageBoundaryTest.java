package com.arte.core.pojo.platform;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PlatformPackageBoundaryTest {
    private static final Path SOURCE = Path.of("src/main/java/com/arte/core");
    private static final Pattern ENUM_DECLARATION = Pattern.compile("\\benum\\s+([A-Za-z_$][\\w$]*)");

    @Test
    void domainAndContractsHaveNoReverseDependenciesOrPersistenceTypes() throws Exception {
        for (String area : List.of("pojo/platform", "pojo/workspace", "pojo/access",
                "api/platform", "api/workspace", "api/access", "spi/platform", "spi/workspace", "spi/access",
                "application/platform", "application/workspace", "application/access")) {
            try (var paths = Files.walk(SOURCE.resolve(area))) {
                for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                    for (String line : Files.readAllLines(path)) {
                        if (!line.startsWith("import ")) continue;
                        if (line.equals("import reactor.core.publisher.Mono;") && List.of(
                                Path.of("spi/platform/PublicTransactionRunner.java"),
                                Path.of("spi/platform/PublicOutboxStore.java"),
                                Path.of("spi/workspace/WorkspaceProvisioningParticipant.java")).contains(SOURCE.relativize(path))) continue;
                        for (String forbidden : List.of("com.arte.ainew.", "com.arte.ai.", "com.arte.app.",
                                "reactor.", "org.springframework.", "com.baomidou.", "jakarta.persistence.")) {
                            assertFalse(line.contains(forbidden), path + ": " + line);
                        }
                    }
                }
            }
        }
    }

    @Test
    void contractPackagesAllowOnlyTheExistingViewEnumAndFailClosedDefaults() throws Exception {
        for (String area : List.of("pojo/platform", "pojo/workspace", "pojo/access", "api/platform",
                "api/workspace", "api/access", "spi/platform", "spi/workspace", "spi/access")) {
            try (var paths = Files.walk(SOURCE.resolve(area))) {
                for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                    var source = Files.readString(path);
                    var relativePath = SOURCE.relativize(path);
                    var enums = ENUM_DECLARATION.matcher(source).results()
                            .map(declaration -> declaration.group(1)).toList();
                    var expectedEnums = relativePath.equals(Path.of("pojo/workspace/TenantDirectoryViews.java"))
                            ? List.of("ViewLevel") : List.<String>of();
                    assertEquals(expectedEnums, enums, path.toString());
                    assertFalse(source.contains("return null;"), path.toString());
                    // Optional closure ports reject calls when an adapter has not implemented them.
                    var remaining = source.replaceAll("\\s+", " ");
                    if (relativePath.equals(Path.of("spi/workspace/TenantStore.java"))) {
                        remaining = remaining.replaceFirst(Pattern.quote(
                                "default Optional<Tenant> lockForClosure(com.arte.core.pojo.platform.Scope scope, String operationId) { "
                                        + "throw new UnsupportedOperationException(\"Durable closure gate is not installed\"); }"), "");
                    } else if (relativePath.equals(Path.of("spi/workspace/WorkspaceMembershipStore.java"))) {
                        remaining = remaining.replaceFirst(Pattern.quote(
                                "default boolean ownsWorkspace(String tenantId, String subjectId) { "
                                        + "throw new UnsupportedOperationException(\"Tenant membership cascade is unavailable\"); }"), "");
                        remaining = remaining.replaceFirst(Pattern.quote(
                                "default void revokeTenantAccess(String tenantId, String subjectId) { "
                                        + "throw new UnsupportedOperationException(\"Tenant membership cascade is unavailable\"); }"), "");
                    }
                    assertFalse(remaining.contains("UnsupportedOperationException"), path.toString());
                }
            }
        }
    }
}
