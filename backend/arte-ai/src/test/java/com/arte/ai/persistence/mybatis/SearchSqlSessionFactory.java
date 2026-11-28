package com.arte.ai.persistence.mybatis;

import com.arte.ai.config.AiSearchProperties;
import com.arte.ai.persistence.mybatis.mapper.SearchReadMapper;
import com.arte.ai.persistence.mybatis.mapper.SearchSourceMapper;
import com.arte.ai.persistence.mybatis.mapper.SearchSyncMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Objects;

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
        var configuration = new Configuration(new Environment("ai",
                new SpringManagedTransactionFactory(), Objects.requireNonNull(dataSource, "dataSource")));
        // 内部快照包含输入及授权信息，避免全局 SQL debug 将参数写入日志。
        configuration.setLogImpl(org.apache.ibatis.logging.nologging.NoLoggingImpl.class);
        configuration.addInterceptor(new ExecutionSqlDiagnostics(diagnostics));
        configuration.setCacheEnabled(false);
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.setDefaultExecutorType(ExecutorType.SIMPLE);
        configuration.setDefaultStatementTimeout(30);
        for (var mapper : List.of(SearchSourceMapper.class, SearchSyncMapper.class, SearchReadMapper.class)) {
            String path = "ai/persistence/" + mapper.getSimpleName() + ".xml";
            try (var input = new ClassPathResource(path).getInputStream()) {
                new XMLMapperBuilder(input, configuration, path, configuration.getSqlFragments()).parse();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Cannot load mapper " + path, e);
            }
        }
        return new SqlSessionFactoryBuilder().build(configuration);
    }
}
