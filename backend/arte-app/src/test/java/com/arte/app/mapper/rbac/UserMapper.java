package com.arte.app.mapper.rbac;

import com.arte.app.platform.identity.RbacAccountReader.AccountQueries;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.core.annotations.MybatisParams;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * @author zhangsc
 * @since 2025/1/15 13:34
 */
@Mapper
@MybatisParams(value = "arte_rbac_user", queryFields = {})
public interface UserMapper extends AccountQueries, AutoCloseable {

    UserDto selectById(@Param("id") long id);

    int deleteById(@Param("id") long id);

    /**
     * 身份核验只读取账户主键、名称、状态和创建时间，不加载密码或权限集合。
     * 每次执行 SQL，并清理当前会话查询缓存，避免停用／改名后继续使用旧快照。
     */
    List<UserDto> selectIdentityByName(@Param("name") String name);

    List<UserDto> selectIdentityById(@Param("id") long id);

    /**
     * 当前读必须由调用方提供 app 物理库事务；锁持续到该事务结束。
     */
    List<UserDto> selectCurrentIdentityById(@Param("id") long id);
}
