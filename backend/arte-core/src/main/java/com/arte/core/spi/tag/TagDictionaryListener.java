package com.arte.core.spi.tag;

import com.arte.core.pojo.platform.PublicEvent;

/**
 * 在标签字典事件的原事务登记模块的持久化投影工作。
 * 实现仅访问同库，不调用外部服务；失败时字典变更一并回滚。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
@FunctionalInterface
public interface TagDictionaryListener {

    void changed(PublicEvent event);
}
