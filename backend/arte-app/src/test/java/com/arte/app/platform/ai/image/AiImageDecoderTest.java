package com.arte.app.platform.ai.image;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖允许的格式、动画首帧、伪造类型、损坏数据和派生大小上限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
class AiImageDecoderTest {
    private static final String WEBP = "UklGRhwAAABXRUJQVlA4TA8AAAAvA4AAAAcQ/Y/+ByKi/wEA";
    private static final String ANIMATED_WEBP = "UklGRoQAAABXRUJQVlA4WAoAAAACAAAAAwAAAgAAQU5JTQYAAAD/////AABBTk1G"
            + "KAAAAAAAAAAAAAMAAAIAAGQAAAJWUDhMDwAAAC8DgAAABxD9j/4HIqL/AQBBTk1GKAAAAAAAAAAAAAMAAAIAAGQAAABWUDhM"
            + "DwAAAC8DgAAABxDR//4HIqL/AQA=";

    @TempDir Path temporary;

    @Test
    void producesFixedDerivativeForJpegPngGifAndWebp() throws Exception {
        BufferedImage red = new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 3; y++) {
                red.setRGB(x, y, 0xffff0000);
            }
        }
        for (String type : new String[] {"jpeg", "png", "gif"}) {
            Path path = temporary.resolve("input." + type);
            assertTrue(ImageIO.write(red, type, path.toFile()));
            assertImage(path, type, 1);
        }
        ImageWriter gif = ImageIO.getImageWritersByFormatName("gif").next();
        Path gifPath = temporary.resolve("animated.gif");
        try (ImageOutputStream output = ImageIO.createImageOutputStream(gifPath.toFile())) {
            gif.setOutput(output);
            gif.prepareWriteSequence(null);
            gif.writeToSequence(new javax.imageio.IIOImage(red, null, null), null);
            gif.writeToSequence(new javax.imageio.IIOImage(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), null, null), null);
            gif.endWriteSequence();
        } finally {
            gif.dispose();
        }
        assertImage(gifPath, "gif", 2);
        Path webp = Files.write(temporary.resolve("input.webp"), Base64.getDecoder().decode(WEBP));
        assertImage(webp, "webp", 1);
        Path animated = Files.write(temporary.resolve("animated.webp"), Base64.getDecoder().decode(ANIMATED_WEBP));
        assertImage(animated, "webp", 2);
    }

    @Test
    void rejectsTypeSpoofingTrailingBytesAndSmallDerivativeCap() throws Exception {
        Path source = temporary.resolve("source.png");
        Path output = temporary.resolve("output");
        ImageIO.write(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", source.toFile());
        assertEquals(AiUploadFailure.INVALID,
                assertThrows(AiUploadFailure.class, () -> AiImageDecoder.validate(source, "image/jpeg", output, 1024)).code);
        assertEquals(AiUploadFailure.LIMIT,
                assertThrows(AiUploadFailure.class, () -> AiImageDecoder.validate(source, "image/png", output, 8)).code);
        Files.write(source, new byte[] {1}, java.nio.file.StandardOpenOption.APPEND);
        assertEquals(AiUploadFailure.INVALID,
                assertThrows(AiUploadFailure.class, () -> AiImageDecoder.validate(source, "image/png", output, 1024)).code);
    }

    private void assertImage(Path source, String type, int frames) throws Exception {
        Path output = Files.createTempFile(temporary, "normalized-", ".img");
        AiImageDecoder.ImageInfo image = AiImageDecoder.validate(source, "image/" + type, output, 1024);
        assertEquals(frames, image.frames());
        assertEquals(4, image.width());
        assertEquals(3, image.height());
        assertEquals(type.equals("jpeg") ? "image/jpeg" : "image/png", image.derivativeType());
        BufferedImage first = ImageIO.read(output.toFile());
        assertTrue(((first.getRGB(1, 1) >>> 16) & 0xff) > 230);
        assertTrue((first.getRGB(1, 1) & 0xff) < 20);
    }
}
