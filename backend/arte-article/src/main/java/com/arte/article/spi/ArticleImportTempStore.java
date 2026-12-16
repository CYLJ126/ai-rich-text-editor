package com.arte.article.spi;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * 定义导入任务私有临时对象的分片上传、下载和删除操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
public interface ArticleImportTempStore {
    String QINIU_PREFIX = "article-import/v2/";
    String DATABASE_PREFIX = "article-import/db/v2/";

    default String objectPrefix() {
        return QINIU_PREFIX;
    }

    static boolean isObjectKey(String prefix, String key) {
        return key.startsWith(prefix) && ObjectKeyFormat.TAIL.matcher(key.substring(prefix.length())).matches();
    }

    /** 任务 ID、临时文件 ID 和保留文件名组成的对象键后缀。 */
    final class ObjectKeyFormat {
        private static final Pattern TAIL = Pattern.compile(
                "[0-9a-f-]{36}/[0-9a-f-]{36}/(source[.]zip|plan[.]pack|review[.]json[.]gz)");

        private ObjectKeyFormat() {}
    }

    String begin(String key, Instant deadline) throws IOException;

    void upload(String key, String uploadId, Instant deadline, Path file) throws IOException;

    boolean exists(String key) throws IOException;

    void download(String key, Path target, long expectedSize) throws IOException;

    void abort(String key, String uploadId) throws IOException;

    void delete(String key) throws IOException;

}
