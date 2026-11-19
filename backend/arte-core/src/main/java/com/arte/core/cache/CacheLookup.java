package com.arte.core.cache;

import java.util.Objects;

/**
 * 缓存读取的三种结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:27 ✾
 */
public sealed interface CacheLookup<V> {

    /**
     * 缓存命中，值始终非空。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 12:27 ✾
     */
    record Hit<V>(V value) implements CacheLookup<V> {
        public Hit {
            Objects.requireNonNull(value);
        }
    }

    /**
     * 权威查询已确认数据不存在。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 12:27 ✾
     */
    record Negative<V>() implements CacheLookup<V> {
    }

    /**
     * 缓存中没有对应记录。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 12:27 ✾
     */
    record Miss<V>() implements CacheLookup<V> {
    }
}
