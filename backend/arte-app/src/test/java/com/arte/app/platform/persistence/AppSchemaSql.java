package com.arte.app.platform.persistence;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Loads the portions of the deployment schema needed by isolated test fixtures. */
public enum AppSchemaSql {
    IDENTITY("identity", "platform-ddl"),
    WORKSPACE("workspace", "platform-ddl"),
    PERSONAL_POLICY_TEMPLATE("personal-policy-template", "platform-ddl", "platform-dml"),
    RESOURCE_ACL("resource-acl", "platform-ddl"),
    MEMBERSHIP_INVITATION("membership-invitation", "platform-ddl"),
    TAG("tag", "platform-ddl"),
    AI_CONTROL("ai-control", "platform-ddl", "platform-dml"),
    MODEL_RESOURCE("model-resource", "ai-ddl"),
    MODEL_ACL_SCOPE("model-acl-scope", "ai-ddl"),
    MODEL_DRAFT("model-draft", "ai-ddl"),
    MODEL_PUBLICATION("model-publication", "ai-ddl"),
    MODEL_SHARING("model-sharing", "ai-ddl"),
    MODEL_EGRESS_POLICY("model-egress-policy", "ai-ddl", "ai-dml"),
    RBAC_TABLES("tables", "rbac-ddl"),
    ENVIRONMENT_MENU("environment-menu", "rbac-dml"),
    TOOL_PERMISSIONS("tool-permissions", "rbac-dml"),
    TENANT_GOVERNANCE_PERMISSIONS("tenant-governance-permissions", "rbac-dml");

    private static final String SECTION_PREFIX = "\n-- section: ";
    private final List<Path> files;
    private final String section;

    AppSchemaSql(String section, String... scripts) {
        this.section = section;
        this.files = Arrays.stream(scripts).map(script -> Path.of("scripts", "arte-" + script + "-mysql.sql")).toList();
    }

    public String read() throws IOException {
        var combined = new StringBuilder();
        for (Path file : files) {
            combined.append(readSection(file)).append('\n');
        }
        return combined.toString();
    }

    private String readSection(Path file) throws IOException {
        String sql = Files.readString(file).replace("\r\n", "\n");
        String marker = SECTION_PREFIX + section + "\n";
        int markerStart = sql.indexOf(marker);
        if (markerStart < 0) {
            throw new IOException("Missing SQL section " + section + " in " + file);
        }
        int start = markerStart + marker.length();
        int end = sql.indexOf(SECTION_PREFIX, start);
        return end < 0 ? sql.substring(start) : sql.substring(start, end);
    }

    public Resource resource() throws IOException {
        return new ByteArrayResource(read().getBytes(StandardCharsets.UTF_8), files + "#" + section);
    }
}
