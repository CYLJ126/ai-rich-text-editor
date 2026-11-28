package com.arte.app.platform.identity;

import com.arte.app.platform.identity.RbacToolPermissionReader.RoleState;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;

import javax.sql.DataSource;
import java.util.List;

public final class RbacToolPermissionFixture {

    private RbacToolPermissionFixture() {
    }

    public static RbacToolPermissionReader reader(DataSource source) {
        var config = new Configuration(new Environment("tool-rbac", new SpringManagedTransactionFactory(), source));
        config.setCacheEnabled(false);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setDefaultStatementTimeout(30);
        config.setLogImpl(org.apache.ibatis.logging.nologging.NoLoggingImpl.class);
        config.addMapper(PermissionQueries.class);
        var queries = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config)).getMapper(PermissionQueries.class);
        return new RbacToolPermissionReader(source, queries);
    }

    public interface PermissionQueries extends RbacToolPermissionReader.Permissions {
        @Select({"<script>SELECT target FROM arte_rbac_relation WHERE source=#{name} AND binding_type=#{kind} ORDER BY target LIMIT 257",
                "<if test='current'> FOR UPDATE</if></script>"})
        List<String> relations(@Param("name") String name, @Param("kind") String kind, @Param("current") boolean current);

        @Select({"<script>SELECT role_code AS code,status FROM arte_rbac_role WHERE role_code IN",
                "<foreach collection='codes' item='code' open='(' separator=',' close=')'>#{code}</foreach>",
                "ORDER BY role_code <if test='current'>FOR UPDATE</if></script>"})
        List<RoleState> roles(@Param("codes") List<String> codes, @Param("current") boolean current);

        @Select({"<script>SELECT target FROM arte_rbac_relation WHERE binding_type='role_to_operation' AND source IN",
                "<foreach collection='codes' item='code' open='(' separator=',' close=')'>#{code}</foreach>",
                "ORDER BY source,target LIMIT 1025 <if test='current'>FOR UPDATE</if></script>"})
        List<String> roleOperations(@Param("codes") List<String> codes, @Param("current") boolean current);
    }
}
