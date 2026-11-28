package com.arte.app.pojo.platform;

import lombok.Data;

import java.io.Serial;

/**
 * 公共 ACL 持久化记录；不继承旧业务实体，不参与旧创建人过滤。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 17:50 ✾
 */
@Data

public class PlatformResourceGrantPo implements java.io.Serializable {

    @Serial
    private static final long serialVersionUID = -746377929906659864L;

    private String id;
    private String resourceKey;
    private String sourceIdentityDigest;
    private String payload;
    private Long version;
}
