package com.arte.app.api.rbac;

import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.pojo.rbac.param.RoleParam;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * <p>
 * RBAC 关系表 服务类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-13
 */
public interface RbacRelationService {

    Mono<Boolean> replaceBindings(String actor, String source, List<String> targets, RbacRelationEnum type);

    Mono<Boolean> assignRoleToUsers(String actor, RoleParam param);

}
