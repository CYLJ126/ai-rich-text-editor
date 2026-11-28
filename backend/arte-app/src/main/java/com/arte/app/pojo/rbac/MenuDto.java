package com.arte.app.pojo.rbac;

import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.cache.CacheTypeInfo;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;

/**
 * <p>
 * 菜单表
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
@Getter
@Setter
@ToString
@Accessors(chain = true)
@CacheTypeInfo(cacheType = CacheTypeEnum.MENU, cacheKeyType = String.class, cacheValueType = MenuDto.class)
public class MenuDto extends MenuPo implements Serializable {

    @Serial
    private static final long serialVersionUID = 441634910466238629L;

    List<MenuDto> children;

    private Boolean assigned;
}
