package com.arte.app.config.bean;

import lombok.Data;
import lombok.ToString;

import java.time.Duration;

/**
 * 认证参数配置
 *
 * @author zhangsc
 */
@Data
public class WebSecurityProperties {

    /**
     * Request Headers ： Authorization
     */
    private String header;

    /**
     * 令牌前缀，最后留个空格 Bearer
     */
    private String tokenStartWith;

    /**
     * 生成令牌的 key
     */
    @ToString.Exclude
    private String base64SecretKey;

    /**
     * Redis 登录会话有效期。认证通过时按同一时长续期。
     */
    private Duration sessionTtl = Duration.ofHours(2);

    /**
     * 在线用户 key，根据 key 查询 redis 中在线用户的数据
     */
    private String onlineKey;

    /**
     * 新建用户的初始密码，由部署配置提供。
     */
    @ToString.Exclude
    private String defaultPassword;

    public void setSessionTtl(Duration sessionTtl) {
        if (sessionTtl == null || sessionTtl.isZero() || sessionTtl.isNegative()) {
            throw new IllegalArgumentException("jwt.session-ttl must be positive");
        }
        this.sessionTtl = sessionTtl;
    }

    public String getTokenStartWith() {
        return tokenStartWith + " ";
    }
}
