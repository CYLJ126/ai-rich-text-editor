package com.arte.core.spi.platform;

import com.arte.core.pojo.platform.PublicEvent;

/**
 * 尚待迁移的同库 JDBC 发件箱写入接口
 * <p>
 * 与状态变更同事务保存可靠事件，提交后由适配器投递。重复 ID 同内容幂等，不同内容必须报冲突。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:04 ✾
 */
public interface JdbcOutboxStore {

    /**
     * 与状态变更同事务保存可靠事件，相同事件 ID 的内容冲突时报告失败。
     */
    void append(PublicEvent event);
}
