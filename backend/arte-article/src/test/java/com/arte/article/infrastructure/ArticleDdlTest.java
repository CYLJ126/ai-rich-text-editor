package com.arte.article.infrastructure;

import com.arte.core.spi.platform.PublicTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 在 H2 上验证文章建表脚本的约束和隔离。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
class ArticleDdlTest {

    @Test
    void appliesOnlyNewTablesAndRejectsCrossScopeReferencesAndInvalidVersions() throws Exception {
        String ddl = Files.readString(Path.of("scripts/arte-article-ac0-ddl-mysql.sql"));
        String schema = ddl.replaceAll("(?im)^--.*$", "");
        String[] statements = schema.split(";");
        for (String statement : statements) {
            if (!statement.isBlank()) {
                assertTrue(statement.stripLeading().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT)
                        .startsWith("create table if not exists arte_article_"), statement);
            }
        }
        assertFalse(schema.toLowerCase(Locale.ROOT).contains("on delete cascade"));
        assertFalse(schema.toLowerCase(Locale.ROOT).contains("references arte_rt_"));

        String h2Ddl = ddl.replace(" character set ascii collate ascii_bin", "")
                .replaceAll("(?im)^\\h*engine\\h*=.*\\R", "")
                .replace("json_valid(canonical_json)", "canonical_json is json");
        try (SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL", "sa", "", true)) {
            verifyConstraints(h2Ddl, source);
        }
    }

    private static void verifyConstraints(String h2Ddl, SingleConnectionDataSource source) throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE arte_rt_guard(id int PRIMARY KEY)");
        jdbc.update("INSERT INTO arte_rt_guard VALUES (7)");
        try (Connection connection = source.getConnection()) {
            ByteArrayResource script = new ByteArrayResource(h2Ddl.getBytes(StandardCharsets.UTF_8));
            ScriptUtils.executeSqlScript(connection, script);
            ScriptUtils.executeSqlScript(connection, script);
        }
        assertEquals(7, jdbc.queryForObject("SELECT id FROM arte_rt_guard", Integer.class));
        assertEquals(Set.of("ARTE_ARTICLE_DOCUMENT", "ARTE_ARTICLE_REVISION", "ARTE_ARTICLE_DRAFT",
                        "ARTE_ARTICLE_LOCATION", "ARTE_ARTICLE_FOLDER", "ARTE_ARTICLE_REVISION_CHECKPOINT"),
                Set.copyOf(jdbc.queryForList("""
                        SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'
                        AND TABLE_NAME LIKE 'ARTE_ARTICLE_%'
                        """, String.class)));

        jdbc.update("""
                INSERT INTO arte_article_folder
                (id,tenant_id,workspace_id,parent_id,name,sort_rank,state,version,created_by,updated_by,created_at,updated_at)
                VALUES ('folder-b','tenant','space-b',NULL,'目录',0,'ACTIVE',0,'alice','alice',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO arte_article_document
                (id,tenant_id,workspace_id,state,title,author_display,current_revision,version,created_by,updated_by,created_at,updated_at)
                VALUES ('doc-a','tenant','space-a','ACTIVE','中文','作者',1,0,'alice','alice',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        assertRestrictionMode(jdbc);
        // 用现有行模拟 V2.1 安装，核验升级默认值和约束。
        jdbc.execute("ALTER TABLE arte_article_document DROP CONSTRAINT ck_article_document_restriction_mode");
        jdbc.execute("ALTER TABLE arte_article_document DROP COLUMN access_restriction_mode");
        String upgrade = Files.readString(Path.of("scripts/arte-article-ac0-v2.11-upgrade-mysql.sql"))
                .replace(" character set ascii collate ascii_bin", "")
                .replaceFirst("(?i),\\s+add constraint", ";\nALTER TABLE arte_article_document ADD CONSTRAINT");
        try (Connection connection = source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(upgrade.getBytes(StandardCharsets.UTF_8)));
        }
        assertRestrictionMode(jdbc);
        assertEquals(0L, jdbc.queryForObject("SELECT version FROM arte_article_document WHERE id = 'doc-a'", Long.class));
        String revision = """
                INSERT INTO arte_article_revision
                (tenant_id,workspace_id,article_id,revision_no,document_schema,digest_version,converter_version,canonical_json,
                 content_digest,metadata_snapshot,origin_kind,created_by,created_at)
                VALUES ('tenant',?,'doc-a',1,'article-tiptap-v1','article-json-sha256-v1','article-text-v1',?,
                        ?, '{}','CREATE','alice',CURRENT_TIMESTAMP)
                """;
        String validDocument = "{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\",\"attrs\":{\"nodeId\":\"p-1\"}}]}";
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update(revision, "space-b", validDocument, "0".repeat(64)));
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update(revision, "space-a", "not json", "0".repeat(64)));
        jdbc.update(revision.replace("'{}'", "?"), "space-a", validDocument, "0".repeat(64), """
                {"title":"中文","metadata":{"cover":"https://example.com/cover.png","summary":"卡片摘要"}}
                """);
        var articles = new ArticleJdbcStore(new ArticlePersistenceContext(source, mock(PublicTransactionRunner.class)));
        var head = articles.head("tenant", "doc-a", false).orElseThrow().view();
        var card = articles.withMetadata(List.of(head)).getFirst();
        assertEquals("https://example.com/cover.png", card.cover());
        assertEquals("卡片摘要", card.summary());
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO arte_article_location(tenant_id,workspace_id,article_id,folder_id,sort_rank,version,updated_at)
                VALUES ('tenant','space-a','doc-a','folder-b',0,0,CURRENT_TIMESTAMP)
                """));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE arte_article_document SET version = 9007199254740992 WHERE id = 'doc-a'"));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "DELETE FROM arte_article_document WHERE id = 'doc-a'"));
        assertEquals(validDocument, jdbc.queryForObject("SELECT canonical_json FROM arte_article_revision", String.class));
    }

    private static void assertRestrictionMode(JdbcTemplate jdbc) {
        assertEquals("UNRESTRICTED", jdbc.queryForObject(
                "SELECT access_restriction_mode FROM arte_article_document WHERE id = 'doc-a'", String.class));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE arte_article_document SET access_restriction_mode = 'INVALID' WHERE id = 'doc-a'"));
    }
}
