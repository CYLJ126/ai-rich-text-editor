package com.arte.app.platform.ai.image;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖常见栅格格式、动画按序取样、伪造类型、损坏数据和派生大小上限。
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
        for (String type : new String[] {"jpeg", "png", "gif", "bmp", "tiff"}) {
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
    void selectsFourOrderedFramesAndCompositesGifRestoration() throws Exception {
        Path source = temporary.resolve("sequence.gif");
        int red = 0xffe30000;
        int green = 0xff00cf00;
        int blue = 0xff0033db;
        int yellow = 0xffe3e300;
        int cyan = 0xff00d5d5;
        int magenta = 0xffe300e3;
        ImageWriter gif = ImageIO.getImageWritersByFormatName("gif").next();
        try (ImageOutputStream output = ImageIO.createImageOutputStream(source.toFile())) {
            gif.setOutput(output);
            gif.prepareWriteSequence(null);
            frame(gif, red, 4, 3, 0, 0, "doNotDispose");
            frame(gif, green, 1, 1, 1, 1, "restoreToPrevious");
            frame(gif, yellow, 1, 1, 0, 1, "doNotDispose");
            frame(gif, blue, 1, 1, 2, 1, "doNotDispose");
            frame(gif, cyan, 1, 1, 3, 0, "doNotDispose");
            frame(gif, magenta, 1, 1, 3, 1, "doNotDispose");
            gif.endWriteSequence();
        } finally {
            gif.dispose();
        }
        Path output = temporary.resolve("storyboard.png");
        AiImageDecoder.ImageInfo info = AiImageDecoder.validate(source, "image/gif", output, 1024 * 1024);
        assertEquals(6, info.frames());
        assertEquals(4, info.sampleFrames());
        assertEquals(AiImageDecoder.STORYBOARD_TRANSFORM, info.transform());
        BufferedImage sheet = ImageIO.read(output.toFile());
        assertColor(red, sheet.getRGB(192, 280));
        assertColor(green, sheet.getRGB(512 + 192, 280));
        assertColor(red, sheet.getRGB(192, 536 + 280));
        assertColor(blue, sheet.getRGB(320, 536 + 280));
        assertColor(magenta, sheet.getRGB(512 + 448, 536 + 280));
    }

    private static void assertColor(int expected, int actual) {
        for (int shift : new int[] {0, 8, 16}) {
            assertTrue(Math.abs(((expected >>> shift) & 255) - ((actual >>> shift) & 255)) <= 5,
                    () -> "Expected " + Integer.toHexString(expected) + " but was " + Integer.toHexString(actual));
        }
    }

    @Test
    void compositesOffsetWebpFramesOnTheFullCanvas() throws Exception {
        byte[] bytes = Base64.getDecoder().decode(ANIMATED_WEBP);
        bytes[24] = 5;
        bytes[27] = 4;
        bytes[100] = 1;
        bytes[103] = 1;
        Path source = Files.write(temporary.resolve("offset.webp"), bytes);
        Path output = temporary.resolve("offset.png");
        AiImageDecoder.ImageInfo info = AiImageDecoder.validate(source, "image/webp", output, 1024 * 1024);
        assertEquals(6, info.width());
        assertEquals(5, info.height());
        assertEquals(2, info.sampleFrames());
        BufferedImage sheet = ImageIO.read(output.toFile());
        assertColor(sheet.getRGB(45, 100), sheet.getRGB(512 + 45, 100));
        assertNotEquals(sheet.getRGB(387, 364), sheet.getRGB(512 + 387, 364));
    }

    private static void frame(ImageWriter gif, int rgb, int width, int height, int x, int y, String disposal) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(new java.awt.Color(rgb));
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        javax.imageio.metadata.IIOMetadata metadata = gif.getDefaultImageMetadata(
                javax.imageio.ImageTypeSpecifier.createFromRenderedImage(image), null);
        String format = metadata.getNativeMetadataFormatName();
        javax.imageio.metadata.IIOMetadataNode nodes = (javax.imageio.metadata.IIOMetadataNode) metadata.getAsTree(format);
        javax.imageio.metadata.IIOMetadataNode position = (javax.imageio.metadata.IIOMetadataNode) nodes
                .getElementsByTagName("ImageDescriptor").item(0);
        position.setAttribute("imageLeftPosition", Integer.toString(x));
        position.setAttribute("imageTopPosition", Integer.toString(y));
        javax.imageio.metadata.IIOMetadataNode control = (javax.imageio.metadata.IIOMetadataNode) nodes
                .getElementsByTagName("GraphicControlExtension").item(0);
        control.setAttribute("disposalMethod", disposal);
        metadata.setFromTree(format, nodes);
        gif.writeToSequence(new javax.imageio.IIOImage(image, null, metadata), null);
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

    @Test
    void acceptsOnlyBoundedStaticSvgWithoutExternalOrActiveElements() throws Exception {
        Path input = temporary.resolve("image.svg");
        String header = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 120 80\">";
        Files.writeString(input, header + "<rect width=\"120\" height=\"80\" fill=\"#47a\"/></svg>");
        AiNativeImageCodec.svg(input);
        for (String content : new String[] {
                "<script>void 0</script>", "<image href=\"file:///unavailable\"/>",
                "<rect onload=\"void 0\"/>", "<rect fill=\"url(https://example.invalid/color)\"/>",
                "<foreignObject/>", "<style>@import 'external.css';</style>"}) {
            Files.writeString(input, header + content + "</svg>");
            assertEquals(AiUploadFailure.INVALID, assertThrows(AiUploadFailure.class, () -> AiNativeImageCodec.svg(input)).code);
        }
        Files.writeString(input, "<!DOCTYPE svg SYSTEM 'file:///unavailable'>" + header + "</svg>");
        assertEquals(AiUploadFailure.INVALID, assertThrows(AiUploadFailure.class, () -> AiNativeImageCodec.svg(input)).code);
        Files.writeString(input, header.replace("120 80", "8192 8192") + "</svg>");
        assertEquals(AiUploadFailure.LIMIT, assertThrows(AiUploadFailure.class, () -> AiNativeImageCodec.svg(input)).code);
    }

    @Test
    void appliesTiffOrientationEvenWhenTheOriginalFileExceedsTheExifBufferSize() throws Exception {
        BufferedImage image = new BufferedImage(640, 400, BufferedImage.TYPE_INT_RGB);
        Path input = temporary.resolve("rotated.tiff");
        ImageWriter writer = ImageIO.getImageWritersByFormatName("TIFF").next();
        try (ImageOutputStream output = ImageIO.createImageOutputStream(input.toFile())) {
            writer.setOutput(output);
            ImageWriteParam parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_DISABLED);
            javax.imageio.plugins.tiff.TIFFDirectory directory = javax.imageio.plugins.tiff.TIFFDirectory.createFromMetadata(
                    writer.getDefaultImageMetadata(javax.imageio.ImageTypeSpecifier.createFromRenderedImage(image), parameters));
            javax.imageio.plugins.tiff.TIFFTag tag = javax.imageio.plugins.tiff.BaselineTIFFTagSet.getInstance()
                    .getTag(javax.imageio.plugins.tiff.BaselineTIFFTagSet.TAG_ORIENTATION);
            directory.addTIFFField(new javax.imageio.plugins.tiff.TIFFField(tag, javax.imageio.plugins.tiff.TIFFTag.TIFF_SHORT,
                    1, new char[]{6}));
            writer.write(null, new javax.imageio.IIOImage(image, null, directory.getAsMetadata()), parameters);
        } finally {
            writer.dispose();
        }
        assertTrue(Files.size(input) > 256 * 1024);
        AiImageDecoder.ImageInfo result = AiImageDecoder.validate(input, "image/tiff", temporary.resolve("rotated.png"), 1024 * 1024);
        assertEquals(400, result.derivativeWidth());
        assertEquals(640, result.derivativeHeight());
    }

    private void assertImage(Path source, String type, int frames) throws Exception {
        Path output = Files.createTempFile(temporary, "normalized-", ".img");
        AiImageDecoder.ImageInfo image = AiImageDecoder.validate(source, "image/" + type, output, 1024 * 1024);
        assertEquals(frames, image.frames());
        assertEquals(4, image.width());
        assertEquals(3, image.height());
        assertEquals(type.equals("jpeg") ? "image/jpeg" : "image/png", image.derivativeType());
        BufferedImage first = ImageIO.read(output.toFile());
        int pixel = frames == 1 ? first.getRGB(1, 1) : first.getRGB(256, 280);
        assertTrue(((pixel >>> 16) & 0xff) > 230);
        assertTrue((pixel & 0xff) < 20);
        assertEquals(frames, image.sampleFrames());
        if (frames > 1) {
            assertNotEquals(pixel, first.getRGB(768, 280));
        }
    }
}
