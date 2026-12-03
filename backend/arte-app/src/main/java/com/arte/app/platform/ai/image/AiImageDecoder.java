package com.arte.app.platform.ai.image;

import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Set;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileImageInputStream;
import javax.imageio.stream.FileImageOutputStream;

/**
 * 校验图片容器和解码工作量，固定不带原文件元数据的模型输入派生版本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
final class AiImageDecoder {
    static final String TRANSFORM = "imageio-normalized-v1";
    static final Set<String> TYPES = Set.of("image/jpeg", "image/png", "image/webp", "image/gif");
    private static final int MAX_SIDE = 8192;
    private static final long MAX_PIXELS = 16_000_000;
    private static final long MAX_FRAME_PIXELS = 48_000_000;
    private static final int MAX_FRAMES = 200;

    private AiImageDecoder() {}

    static ImageInfo validate(Path source, String declared, Path derivative, long derivativeLimit) throws IOException {
        try (FileImageInputStream input = new FileImageInputStream(source.toFile())) {
            Shape shape = inspect(input);
            if (!shape.type.equals(declared)) {
                throw AiUploadFailure.invalid();
            }
            input.setByteOrder(ByteOrder.BIG_ENDIAN);
            input.seek(0);
            Iterator<ImageReader> readers = ImageIO.getImageReadersByMIMEType(declared);
            if (!readers.hasNext()) {
                throw AiUploadFailure.storage();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, false, true);
                reader.addIIOReadWarningListener((ignored, message) -> { throw AiUploadFailure.invalid(); });
                int count = reader.getNumImages(true);
                if (count < 1 || (shape.frames > 0 && count != shape.frames)) {
                    throw AiUploadFailure.invalid();
                }
                if (count > MAX_FRAMES) {
                    throw AiUploadFailure.limit();
                }
                long pixels = 0;
                for (int frame = 0; frame < count; frame++) {
                    pixels += pixels(reader.getWidth(frame), reader.getHeight(frame));
                    if (pixels > MAX_FRAME_PIXELS) {
                        throw AiUploadFailure.limit();
                    }
                }
                BufferedImage first = reader.read(0);
                for (int frame = 1; frame < count; frame++) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw AiUploadFailure.storage();
                    }
                    reader.read(frame).flush();
                }
                int width = shape.width > 0 ? shape.width : first.getWidth();
                int height = shape.height > 0 ? shape.height : first.getHeight();
                BufferedImage normalized = normalize(first, shape, width, height);
                String format = declared.equals("image/jpeg") ? "jpeg" : "png";
                try (LimitedImageOutput output = new LimitedImageOutput(derivative, derivativeLimit)) {
                    if (!ImageIO.write(normalized, format, output)) {
                        throw AiUploadFailure.storage();
                    }
                }
                return new ImageInfo(width, height, count, "image/" + format, Files.size(derivative),
                        normalized.getWidth(), normalized.getHeight());
            } finally {
                reader.dispose();
            }
        } catch (AiUploadFailure ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw AiUploadFailure.invalid();
        }
    }

    private static BufferedImage normalize(BufferedImage first, Shape shape, int width, int height) {
        if (shape.x < 0 || shape.y < 0 || (long) shape.x + first.getWidth() > width
                || (long) shape.y + first.getHeight() > height) {
            throw AiUploadFailure.invalid();
        }
        boolean rotated = shape.orientation >= 5;
        BufferedImage target = new BufferedImage(rotated ? height : width, rotated ? width : height,
                shape.type.equals("image/jpeg") ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        AffineTransform transform = switch (shape.orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, width, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, width, height);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, height);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, height, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, height, width);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, width);
            default -> new AffineTransform();
        };
        transform.translate(shape.x, shape.y);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setComposite(java.awt.AlphaComposite.Src);
            graphics.drawImage(first, transform, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static Shape inspect(FileImageInputStream input) throws IOException {
        long signature = input.readLong();
        if (signature == 0x89504e470d0a1a0aL) {
            return png(input);
        }
        if ((signature >>> 48) == 0xffd8) {
            return jpeg(input);
        }
        if ((signature >>> 16) == 0x474946383761L || (signature >>> 16) == 0x474946383961L) {
            return gif(input);
        }
        if ((signature >>> 32) == 0x52494646 && input.readInt() == 0x57454250) {
            return webp(input);
        }
        throw AiUploadFailure.invalid();
    }

    private static Shape png(FileImageInputStream input) throws IOException {
        int width = 0, height = 0, orientation = 1;
        byte[] scratch = new byte[8192];
        while (input.getStreamPosition() + 12 <= input.length()) {
            long size = input.readUnsignedInt();
            byte[] tag = new byte[4];
            input.readFully(tag);
            String name = new String(tag, java.nio.charset.StandardCharsets.US_ASCII);
            long start = input.getStreamPosition();
            if (size > input.length() - start - 4) {
                throw AiUploadFailure.invalid();
            }
            if (name.equals("IHDR")) {
                if (start != 16 || size != 13) {
                    throw AiUploadFailure.invalid();
                }
                width = input.readInt();
                height = input.readInt();
                pixels(width, height);
            }
            if (name.equals("acTL")) {
                throw AiUploadFailure.invalid();
            }
            if (name.equals("eXIf")) {
                orientation = orientation(input, start, size);
            }
            input.seek(start);
            CRC32 crc = new CRC32();
            crc.update(tag);
            for (long remaining = size; remaining > 0;) {
                int block = (int) Math.min(remaining, scratch.length);
                input.readFully(scratch, 0, block);
                crc.update(scratch, 0, block);
                remaining -= block;
            }
            if (crc.getValue() != input.readUnsignedInt()) {
                throw AiUploadFailure.invalid();
            }
            if (name.equals("IEND") && size == 0 && input.getStreamPosition() == input.length() && width > 0) {
                return new Shape("image/png", width, height, 1, 0, 0, orientation);
            }
        }
        throw AiUploadFailure.invalid();
    }

    private static Shape jpeg(FileImageInputStream input) throws IOException {
        input.seek(input.length() - 2);
        if (input.readUnsignedShort() != 0xffd9) {
            throw AiUploadFailure.invalid();
        }
        input.seek(2);
        int orientation = 1;
        while (input.getStreamPosition() + 4 < input.length()) {
            if (input.readUnsignedByte() != 0xff) {
                throw AiUploadFailure.invalid();
            }
            int marker;
            do marker = input.readUnsignedByte(); while (marker == 0xff);
            if (marker == 0xda) {
                break;
            }
            int size = input.readUnsignedShort() - 2;
            long start = input.getStreamPosition();
            if (size < 0 || start + size > input.length()) {
                throw AiUploadFailure.invalid();
            }
            if (marker == 0xe1 && size >= 14 && input.readInt() == 0x45786966 && input.readUnsignedShort() == 0) {
                orientation = orientation(input, start + 6, size - 6);
            }
            input.seek(start + size);
        }
        return new Shape("image/jpeg", 0, 0, 1, 0, 0, orientation);
    }

    private static Shape webp(FileImageInputStream input) throws IOException {
        input.setByteOrder(ByteOrder.LITTLE_ENDIAN);
        input.seek(4);
        if (input.readUnsignedInt() + 8 != input.length()) {
            throw AiUploadFailure.invalid();
        }
        input.seek(12);
        int width = 0, height = 0, frames = 0, x = 0, y = 0, orientation = 1;
        boolean animation = false;
        boolean image = false;
        while (input.getStreamPosition() + 8 <= input.length()) {
            byte[] tag = new byte[4];
            input.readFully(tag);
            String name = new String(tag, java.nio.charset.StandardCharsets.US_ASCII);
            long length = input.readUnsignedInt();
            long start = input.getStreamPosition();
            long end = start + length + (length & 1);
            if (end > input.length()) {
                throw AiUploadFailure.invalid();
            }
            if (name.equals("VP8X") && length == 10 && start == 20) {
                animation = (input.readInt() & 2) != 0;
                width = uint24(input) + 1;
                height = uint24(input) + 1;
                pixels(width, height);
            }
            if (name.equals("EXIF")) {
                orientation = orientation(input, start, length);
            }
            if (name.equals("VP8 ") || name.equals("VP8L")) {
                image = true;
            }
            if (name.equals("ANMF")) {
                if (length < 16 || !animation) {
                    throw AiUploadFailure.invalid();
                }
                int offsetX = 2 * uint24(input);
                int offsetY = 2 * uint24(input);
                int frameWidth = uint24(input) + 1;
                int frameHeight = uint24(input) + 1;
                if (offsetX + frameWidth > width || offsetY + frameHeight > height) {
                    throw AiUploadFailure.invalid();
                }
                if (++frames > MAX_FRAMES) {
                    throw AiUploadFailure.limit();
                }
                if (frames == 1) {
                    x = offsetX;
                    y = offsetY;
                }
            }
            input.seek(end);
        }
        if (input.getStreamPosition() != input.length() || (animation ? frames == 0 || image : !image)) {
            throw AiUploadFailure.invalid();
        }
        return new Shape("image/webp", width, height, animation ? frames : 1, x, y, orientation);
    }

    private static int uint24(FileImageInputStream input) throws IOException {
        return input.readUnsignedByte() | input.readUnsignedByte() << 8 | input.readUnsignedByte() << 16;
    }

    private static Shape gif(FileImageInputStream input) throws IOException {
        input.setByteOrder(ByteOrder.LITTLE_ENDIAN);
        input.seek(6);
        int width = input.readUnsignedShort();
        int height = input.readUnsignedShort();
        pixels(width, height);
        int flags = input.readUnsignedByte();
        input.skipBytes(2);
        skipGifColors(input, flags);
        int frames = 0, x = 0, y = 0;
        long totalPixels = 0;
        while (input.getStreamPosition() < input.length()) {
            int marker = input.readUnsignedByte();
            if (marker == 0x3b && frames > 0 && input.getStreamPosition() == input.length()) {
                return new Shape("image/gif", width, height, frames, x, y, 1);
            }
            if (marker == 0x21) {
                input.readUnsignedByte();
                skipGifBlocks(input);
                continue;
            }
            if (marker != 0x2c) {
                throw AiUploadFailure.invalid();
            }
            int frameX = input.readUnsignedShort();
            int frameY = input.readUnsignedShort();
            int frameWidth = input.readUnsignedShort();
            int frameHeight = input.readUnsignedShort();
            totalPixels += pixels(frameWidth, frameHeight);
            if (++frames > MAX_FRAMES || totalPixels > MAX_FRAME_PIXELS) {
                throw AiUploadFailure.limit();
            }
            if (frameX + frameWidth > width || frameY + frameHeight > height) {
                throw AiUploadFailure.invalid();
            }
            if (frames == 1) {
                x = frameX;
                y = frameY;
            }
            skipGifColors(input, input.readUnsignedByte());
            int codeSize = input.readUnsignedByte();
            if (codeSize < 2 || codeSize > 8) {
                throw AiUploadFailure.invalid();
            }
            skipGifBlocks(input);
        }
        throw AiUploadFailure.invalid();
    }

    private static void skipGifColors(FileImageInputStream input, int flags) throws IOException {
        if ((flags & 0x80) != 0) {
            input.skipBytes(3 * (2 << (flags & 7)));
        }
    }

    private static void skipGifBlocks(FileImageInputStream input) throws IOException {
        for (int length; (length = input.readUnsignedByte()) != 0;) {
            input.skipBytes(length);
        }
    }

    private static int orientation(FileImageInputStream input, long start, long size) throws IOException {
        if (size < 8 || size > 256 * 1024) {
            return 1;
        }
        byte[] exif = new byte[(int) size];
        input.seek(start);
        input.readFully(exif);
        int offset = exif[0] == 'E' && exif[1] == 'x' && size >= 14 ? 6 : 0;
        ByteBuffer buffer = ByteBuffer.wrap(exif, offset, exif.length - offset).slice();
        if (buffer.getShort(0) == 0x4949) {
            buffer.order(ByteOrder.LITTLE_ENDIAN);
        } else if (buffer.getShort(0) != 0x4d4d) {
            return 1;
        }
        if (buffer.getShort(2) != 42) {
            return 1;
        }
        int directory = buffer.getInt(4);
        if (directory < 8 || directory > buffer.limit() - 2) {
            return 1;
        }
        int entries = Math.min(Short.toUnsignedInt(buffer.getShort(directory)), (buffer.limit() - directory - 2) / 12);
        for (int index = 0; index < entries; index++) {
            int position = directory + 2 + index * 12;
            if (buffer.getShort(position) != 274 || buffer.getShort(position + 2) != 3
                    || buffer.getInt(position + 4) != 1) {
                continue;
            }
            int value = buffer.getShort(position + 8);
            return value >= 1 && value <= 8 ? value : 1;
        }
        return 1;
    }

    private static long pixels(int width, int height) {
        long pixels = (long) width * height;
        if (width < 1 || height < 1) {
            throw AiUploadFailure.invalid();
        }
        if (width > MAX_SIDE || height > MAX_SIDE || pixels > MAX_PIXELS) {
            throw AiUploadFailure.limit();
        }
        return pixels;
    }

    /**
     * 已验证的原图和派生内容属性。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    record ImageInfo(int width, int height, int frames, String derivativeType, long derivativeSize,
                     int derivativeWidth, int derivativeHeight) {}

    /**
     * 限制编解码器写入磁盘的上界，包含随机定位后写入。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    private static final class LimitedImageOutput extends FileImageOutputStream {
        private final long limit;
        LimitedImageOutput(Path path, long limit) throws IOException {
            super(path.toFile());
            this.limit = limit;
        }
        @Override public void write(int value) throws IOException {
            check(1);
            super.write(value);
        }
        @Override public void write(byte[] data, int offset, int length) throws IOException {
            check(length);
            super.write(data, offset, length);
        }
        private void check(int bytes) throws IOException {
            if (getStreamPosition() + bytes > limit) {
                throw AiUploadFailure.limit();
            }
        }
    }

    /**
     * 容器声明的画布、首帧位置及方向。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    private record Shape(String type, int width, int height, int frames, int x, int y, int orientation) {}
}
