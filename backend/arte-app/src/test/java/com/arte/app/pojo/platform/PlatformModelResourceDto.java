package com.arte.app.pojo.platform;

import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 模型管理持久化元数据，不承载执行归属或凭据明文。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 22:40 ✾
 */
@Data
@EqualsAndHashCode(callSuper = true)

public class PlatformModelResourceDto extends PlatformModelResourcePo {
    @Serial
    private static final long serialVersionUID = -3638450320751717809L;
}
