package com.arte.article.spi;

import java.util.Optional;

/**
 * 受信的私有附件字节存储，所有对象 key 均由文章模块生成。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public interface ArticlePrivateObjectStore {

    /**
     * 写入私有附件字节。
     */
    void write(String key, byte[] payload);

    /**
     * 按预期大小读取私有对象。
     */
    byte[] read(String key, long expectedSize);

    /**
     * 创建可取消的读取。只有调用 read 时才开始传输。
     */
    default Optional<ReadRequest> prepareRead(String key, long expectedSize) {
        return Optional.empty();
    }

    interface ReadRequest {
        byte[] read();

        void cancel();
    }

    /**
     * 删除指定的私有对象。
     */
    void delete(String key);
}
