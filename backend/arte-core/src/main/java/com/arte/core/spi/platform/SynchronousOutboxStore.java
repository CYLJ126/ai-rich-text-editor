package com.arte.core.spi.platform;

import com.arte.core.pojo.platform.PublicEvent;

/**
 * 同步业务服务的同库发件箱写入约定
 * <p>
 * 与状态变更同事务保存可靠事件，提交后由适配器投递。重复 ID 同内容幂等，不同内容必须报冲突。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:04 ✾
 */
public interface SynchronousOutboxStore {

    /**
     * 与状态变更同事务保存可靠事件，相同事件 ID 的内容冲突时报告失败。
     */
    void append(PublicEvent event);
}
