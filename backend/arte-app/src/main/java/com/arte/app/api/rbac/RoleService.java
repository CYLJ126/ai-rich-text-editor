package com.arte.app.api.rbac;

import reactor.core.publisher.Mono;

import com.baomidou.mybatisplus.extension.service.IService;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.pojo.PageView;

import java.util.Collection;
import java.util.Locale;

/**
 * <p>
 * 角色表 服务类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
public interface RoleService extends IService<RoleDto> {

    Mono<PageView<RoleDto>> selectRoles(RoleParam param, Locale locale);

    Mono<PageView<RoleDto>> listRolesByUser(String userName, Locale locale);

    RoleDto getRole(RoleParam param);

    RoleDto getRoleByCode(String roleCode);

    Mono<RoleDto> getDisplayByCode(RoleParam param);

    Mono<Boolean> addRole(String actor, RoleDto param);

    Mono<Boolean> updateRole(String actor, RoleDto param);

    Mono<Boolean> deactivateRole(String actor, RoleParam param);

    Collection<String> getAuthorities(RoleParam param);

    /**
     * 操作权限变动时，取消相关角色对应权限
     *
     * @param roleCodes      角色编码列表
     * @param operationCodes 操作编码列表
     */
    void cancelOperationsToRole(Collection<String> roleCodes, Collection<String> operationCodes);
}
