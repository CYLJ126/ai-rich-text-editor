package com.arte.app.config.bean;

import lombok.Data;

/**
 * 登录控制属性
 *
 * @author zhangsc
 */
@Data
public class LoginProperties {

    /**
     * 账号单用户 登录
     */
    private boolean singleLogin = false;
}
