package com.arte.app.api.rbac;

import reactor.core.publisher.Mono;
import com.baomidou.mybatisplus.extension.service.IService;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.core.pojo.PageView;

/**
 * <p>
 * 菜单操作表 服务类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-13
 */
public interface MenuOperationService extends IService<MenuOperationDto> {

    PageView<MenuOperationDto> selectMenuOperations(MenuOperationParam param);

    Mono<MenuOperationDto> getMenuOperation(MenuOperationParam param);

    Boolean addMenuOperation(MenuOperationDto param);

    Boolean updateMenuOperation(MenuOperationDto param);

    Boolean deactivateMenuOperation(MenuOperationParam param);
}
