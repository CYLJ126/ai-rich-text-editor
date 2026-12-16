package com.arte.article.spi;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * 定义导入任务私有临时对象的分片上传、下载、列举和删除操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
public interface ArticleImportTempStore {
    /** 供定期对账使用的对象键和创建时间。 */
    record ObjectInfo(String key, Instant createdAt) {}
    /** 指定临时前缀下的一批对象和下一页标记。 */
    record Page(List<ObjectInfo> objects, String next) {}

    String begin(String key, Instant deadline) throws IOException;

    void upload(String key, String uploadId, Instant deadline, Path file) throws IOException;

    boolean exists(String key) throws IOException;

    void download(String key, Path target, long expectedSize) throws IOException;

    void abort(String key, String uploadId) throws IOException;

    void delete(String key) throws IOException;

    Page list(String marker) throws IOException;
}
