package com.arte.ai.persistence.mybatis;

import com.arte.ai.config.AiSearchProperties;
import com.arte.ai.persistence.mybatis.mapper.PayloadMapper;
import com.arte.ai.persistence.mybatis.mapper.SearchReadMapper;
import com.arte.ai.persistence.mybatis.mapper.SearchSourceMapper;
import com.arte.ai.persistence.mybatis.mapper.SearchSyncMapper;
import com.arte.ai.persistence.mybatis.mapper.ToolChatRunMapper;
import org.apache.ibatis.session.SqlSessionFactory;

import javax.sql.DataSource;

/**
 * 为搜索夹具装配查询、同步和结果读取所需的 Mapper。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class SearchSqlSessionFactory {

    private SearchSqlSessionFactory() {
    }

    public static SqlSessionFactory create(DataSource dataSource) {
        return create(dataSource, null);
    }

    /**
     * 后台源读取和进度存储传入独立日志策略；前台搜索读取沿用原诊断。
     */
    public static SqlSessionFactory create(DataSource dataSource, AiSearchProperties.Diagnostics diagnostics) {
        return ExecutionSqlSessionFactory.create(dataSource, new ExecutionSqlDiagnostics(diagnostics),
                SearchSourceMapper.class, SearchSyncMapper.class, SearchReadMapper.class, PayloadMapper.class, ToolChatRunMapper.class);
    }
}
