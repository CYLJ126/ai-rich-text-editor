package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_INVALID_SOURCE;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 文章画布预览
 * <p>
 * 校验编辑端派生的静态位图并重新编码，剥离源文件与附加元数据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
final class ArticleCanvasPreview {

    private ArticleCanvasPreview() {
    }

    static byte[] png(byte[] bytes, String size) {
        int edge = switch (size) {
            case "thumbnail" -> 768;
            case "large" -> 4096;
            default -> throw new IllegalArgumentException("invalid canvas preview size");
        };
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new ArticleFailure(CANVAS_INVALID_SOURCE);
            var reader = readers.next();
            try {
                if (!"png".equalsIgnoreCase(reader.getFormatName())) throw new ArticleFailure(CANVAS_INVALID_SOURCE);
                reader.setInput(input, true, true);
                if (reader.getWidth(0) > edge || reader.getHeight(0) > edge) throw new ArticleFailure(LIMIT_EXCEEDED);
                var image = reader.read(0);
                var result = new ByteArrayOutputStream();
                if (image == null || !ImageIO.write(image, "png", result))
                    throw new ArticleFailure(CANVAS_INVALID_SOURCE);
                if (result.size() > 8 * 1024 * 1024) throw new ArticleFailure(LIMIT_EXCEEDED);
                return result.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException failure) {
            throw new ArticleFailure(CANVAS_INVALID_SOURCE);
        }
    }
}
