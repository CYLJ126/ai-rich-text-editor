package com.arte.app.platform.identity;

import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TOOL 权限部署脚本只登记定义，重复执行保留已有状态和授权关系。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 12:52 ✾
 */
class RbacToolDefinitionScriptTest {
    @Test
    void registersMissingDefinitionsWithoutGrantsOrOverwritingDisabledDefinitions() throws Exception {
        var source = AiR2dbcTestDatabase.h2("mem:tool-rbac-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var database = AiR2dbcTestDatabase.connect(source);
        var toolDefinitions = Path.of("scripts/arte-ai-tool-rbac-dml-mysql.sql");
        var script = Files.readString(toolDefinitions);
        var baseline = Files.readString(Path.of("scripts/arte-rbac-dml-mysql.sql"));
        assertEquals(script.trim(), baseline.substring(baseline.indexOf("-- AI TOOL S1-08:"), baseline.indexOf("-- S2-07：")).trim());
        try {
            var wait = Duration.ofSeconds(10);
            new ResourceDatabasePopulator(new FileSystemResource("scripts/arte-rbac-ddl-mysql.sql")).populate(source).block(wait);
            database.execute("INSERT INTO arte_rbac_menu_operation(menu_code,operation_code,operation_name,status,row_version,create_time) VALUES('aiTool','list','保留已有定义',3,7,CURRENT_TIMESTAMP)");
            database.execute("INSERT INTO arte_rbac_relation(source,target,binding_type,create_time) VALUES('alice','aiTool:list','user_to_operation',CURRENT_TIMESTAMP)");
            var populator = new ResourceDatabasePopulator(new FileSystemResource(toolDefinitions));
            populator.populate(source).then(populator.populate(source)).block(wait);
            assertEquals(6L, database.scalar("SELECT COUNT(*) FROM arte_rbac_menu_operation", Long.class));
            assertEquals(1L, database.scalar("SELECT COUNT(*) FROM arte_rbac_menu_operation WHERE menu_code='aiTool' AND operation_code='approve'", Long.class));
            assertEquals(1L, database.scalar("SELECT COUNT(*) FROM arte_rbac_menu_operation WHERE menu_code='aiTool' AND operation_code='reconcile'", Long.class));
            assertEquals(3, database.scalar("SELECT status FROM arte_rbac_menu_operation WHERE menu_code='aiTool' AND operation_code='list'", Integer.class));
            assertEquals(7, database.scalar("SELECT row_version FROM arte_rbac_menu_operation WHERE menu_code='aiTool' AND operation_code='list'", Integer.class));
            assertEquals(1L, database.scalar("SELECT COUNT(*) FROM arte_rbac_relation", Long.class));
            assertEquals(0L, database.scalar("SELECT COUNT(*) FROM arte_rbac_menu", Long.class));
        } finally {
            database.execute("DROP ALL OBJECTS");
        }
    }
}
