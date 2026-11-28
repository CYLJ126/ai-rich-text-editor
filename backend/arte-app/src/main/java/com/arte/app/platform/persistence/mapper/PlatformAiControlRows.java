package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformAiControlRow;

import java.util.List;

/**
 * 控制目录、预算规则和账户记录的事务查询。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/13 17:22 ✾
 */
public interface PlatformAiControlRows {

    int insertRevision(long version, String payload, String actor);

    int insertRules(PlatformAiControlRow row);

    int insertWorkspace(PlatformAiControlRow row);

    int insertBudget(PlatformAiControlRow row);

    int insertAccount(String key, String owner, String payload);

    int replaceAccount(String key, String owner, String payload);

    int replaceBudget(PlatformAiControlRow row, long expected);

    int replaceWorkspace(PlatformAiControlRow row, long expected);

    int replaceRules(PlatformAiControlRow row, long expected);

    Long head(boolean lock);

    PlatformAiControlRow modelEgress(boolean lock);

    int replaceModelEgress(long expected, long version, String payload);

    /**
     * 当前读发布版本，MySQL 使用共享锁避免不同主体的复核互相排斥。
     */
    Long headCurrent();

    String revision(long version);

    int advance(long expected, long version);

    PlatformAiControlRow workspace(String tenant, String workspace);

    PlatformAiControlRow workspaceRead(String tenant, String workspace);

    /**
     * 独立预算规则按范围锁定，与模型启用共享公共空间治理门控。
     */
    PlatformAiControlRow rules(String tenant, String workspace, boolean current);

    /**
     * 启动时校验安装表存在；不执行 DDL。
     */
    int rulesSafety();

    List<PlatformAiControlRow> budgetsRead(String tenant, String workspace, String subject);

    List<PlatformAiControlRow> budgets(String tenant, String workspace, String subject);

    List<PlatformAiControlRow> workspaceBudgets(String tenant, String workspace);

    String account(String key, String owner);
}
