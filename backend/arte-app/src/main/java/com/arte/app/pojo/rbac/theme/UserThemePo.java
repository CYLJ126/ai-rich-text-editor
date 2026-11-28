package com.arte.app.pojo.rbac.theme;

import com.arte.app.pojo.BaseDto;
import com.arte.core.enums.StatusEnum;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;

/**
 * 用户主题配置实体类
 *
 * @author zhangsc
 * @since 2026/4/13 20:39
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
public class UserThemePo extends BaseDto implements Serializable {

    @Serial
    private static final long serialVersionUID = -5535641320636281126L;
    /**
     * 主键ID
     */
    private Integer id;

    /**
     * 用户ID
     */
    private String userName;

    /**
     * 主题ID
     */
    private String themeId;

    /**
     * 主题名称
     */
    private String themeName;

    /**
     * 是否为暗色模式
     */
    private Boolean isDark;

    /**
     * 状态，0-初始（未激活）；1-正常；2-注销；
     */
    private StatusEnum status;
}