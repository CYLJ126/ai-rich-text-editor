package com.arte.app.platform.ai.image;

import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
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
    static final String STORYBOARD_TRANSFORM = "animation-storyboard-v1";
    static final String RASTER_TRANSFORM = "extended-raster-v1";
    static final Set<String> TYPES = Set.of("image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/tiff",
            AiNativeImageCodec.SVG, AiNativeImageCodec.HEIC, AiNativeImageCodec.HEIF);
    private static final int MAX_SIDE = 8192;
    private static final long MAX_PIXELS = 16_000_000;
    private static final long MAX_FRAME_PIXELS = 48_000_000;
    private static final int MAX_FRAMES = 200;

    private AiImageDecoder() {}

    static boolean rasterPreview(String type) {
        return AiNativeImageCodec.supports(type) || "image/bmp".equals(type) || "image/tiff".equals(type);
    }

    static ImageInfo validate(Path source, String declared, Path derivative, long derivativeLimit) throws IOException {
        if (AiNativeImageCodec.supports(declared)) {
            return rasterize(source, declared, derivative, derivativeLimit);
        }
        try (FileImageInputStream input = new FileImageInputStream(source.toFile())) {
            Shape shape = inspect(input);
            if (!shape.type.equals(declared)) {
                throw AiUploadFailure.invalid();
            }
            input.setByteOrder(ByteOrder.BIG_ENDIAN);
            input.seek(0);
            Iterator<ImageReader> readers = switch (declared) {
                case "image/bmp" -> ImageIO.getImageReadersByFormatName("BMP");
                case "image/tiff" -> ImageIO.getImageReadersByFormatName("TIFF");
                default -> ImageIO.getImageReadersByMIMEType(declared);
            };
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
                int width = shape.width > 0 ? shape.width : reader.getWidth(0);
                int height = shape.height > 0 ? shape.height : reader.getHeight(0);
                boolean animation = count > 1;
                BufferedImage normalized = animation
                        ? AiAnimationStoryboard.compose(reader, width, height, shape.background, shape.sequence, shape.orientation)
                        : normalize(reader.read(0), shape, width, height);
                String format = declared.equals("image/jpeg") ? "jpeg" : "png";
                try (LimitedImageOutput output = new LimitedImageOutput(derivative, derivativeLimit)) {
                    if (!ImageIO.write(normalized, format, output)) {
                        throw AiUploadFailure.storage();
                    }
                }
                return new ImageInfo(width, height, count, "image/" + format, Files.size(derivative),
                        normalized.getWidth(), normalized.getHeight(), animation ? Math.min(4, count) : 1,
                        animation ? STORYBOARD_TRANSFORM : "image/bmp".equals(declared) || "image/tiff".equals(declared)
                                ? RASTER_TRANSFORM : TRANSFORM);
            } finally {
                reader.dispose();
            }
        } catch (AiUploadFailure ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw AiUploadFailure.invalid();
        }
    }

    private static ImageInfo rasterize(Path source, String declared, Path derivative, long limit) throws IOException {
        Path directory = Files.createTempDirectory("arte-image-raster-");
        try {
            Path png = AiNativeImageCodec.render(source, declared, directory, limit);
            ImageInfo image = validate(png, "image/png", derivative, limit);
            return new ImageInfo(image.width, image.height, 1, image.derivativeType, image.derivativeSize,
                    image.derivativeWidth, image.derivativeHeight, 1, RASTER_TRANSFORM);
        } finally {
            try (Stream<Path> files = Files.list(directory)) {
                for (Path file : files.toList()) {
                    Files.deleteIfExists(file);
                }
            }
            Files.deleteIfExists(directory);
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

    static BufferedImage orient(BufferedImage image, int orientation) {
        if (orientation == 1) {
            return image;
        }
        return normalize(image, new Shape("image/png", image.getWidth(), image.getHeight(), 1, 0, 0, orientation),
                image.getWidth(), image.getHeight());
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
        if ((signature >>> 48) == 0x424d) {
            input.setByteOrder(ByteOrder.LITTLE_ENDIAN);
            input.seek(2);
            if (input.readUnsignedInt() != input.length()) {
                throw AiUploadFailure.invalid();
            }
            return new Shape("image/bmp", 0, 0, 1, 0, 0, 1);
        }
        if ((signature >>> 32) == 0x49492a00L || (signature >>> 32) == 0x4d4d002aL) {
            return new Shape("image/tiff", 0, 0, 1, 0, 0, orientation(input, 0, input.length()));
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
        int width = 0, height = 0, frames = 0, x = 0, y = 0, orientation = 1, background = 0;
        List<AiAnimationStoryboard.Frame> sequence = new ArrayList<>();
        boolean animation = false;
        boolean control = false;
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
                input.setByteOrder(ByteOrder.LITTLE_ENDIAN);
            }
            if (name.equals("ANIM")) {
                if (length != 6 || !animation || control || frames != 0) {
                    throw AiUploadFailure.invalid();
                }
                background = input.readInt();
                control = true;
            }
            if (name.equals("VP8 ") || name.equals("VP8L")) {
                image = true;
            }
            if (name.equals("ANMF")) {
                if (length < 16 || !control) {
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
                uint24(input);
                int flags = input.readUnsignedByte();
                if ((flags & ~3) != 0) {
                    throw AiUploadFailure.invalid();
                }
                sequence.add(new AiAnimationStoryboard.Frame(offsetX, offsetY, frameWidth, frameHeight,
                        (flags & 1) == 0 ? 0 : 2, (flags & 2) == 0, background));
            }
            input.seek(end);
        }
        if (input.getStreamPosition() != input.length() || (animation ? frames == 0 || image : !image)) {
            throw AiUploadFailure.invalid();
        }
        return new Shape("image/webp", width, height, animation ? frames : 1, x, y, orientation, sequence, background);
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
        int backgroundIndex = input.readUnsignedByte();
        input.readUnsignedByte();
        int background = gifBackground(input, flags, backgroundIndex);
        int canvasBackground = 0;
        int frames = 0, x = 0, y = 0;
        long totalPixels = 0;
        int disposal = 0;
        boolean transparent = false;
        List<AiAnimationStoryboard.Frame> sequence = new ArrayList<>();
        while (input.getStreamPosition() < input.length()) {
            int marker = input.readUnsignedByte();
            if (marker == 0x3b && frames > 0 && input.getStreamPosition() == input.length()) {
                return new Shape("image/gif", width, height, frames, x, y, 1, sequence, canvasBackground);
            }
            if (marker == 0x21) {
                if (input.readUnsignedByte() == 0xf9) {
                    if (input.readUnsignedByte() != 4) {
                        throw AiUploadFailure.invalid();
                    }
                    int control = input.readUnsignedByte();
                    disposal = (control >> 2) & 7;
                    transparent = (control & 1) != 0;
                    input.skipBytes(3);
                    if (disposal > 3 || input.readUnsignedByte() != 0) {
                        throw AiUploadFailure.invalid();
                    }
                } else {
                    skipGifBlocks(input);
                }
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
                canvasBackground = transparent ? 0 : background;
            }
            sequence.add(new AiAnimationStoryboard.Frame(frameX, frameY, frameWidth, frameHeight, disposal, true,
                    transparent ? 0 : background));
            disposal = 0;
            transparent = false;
            skipGifColors(input, input.readUnsignedByte());
            int codeSize = input.readUnsignedByte();
            if (codeSize < 2 || codeSize > 8) {
                throw AiUploadFailure.invalid();
            }
            skipGifBlocks(input);
        }
        throw AiUploadFailure.invalid();
    }

    private static int gifBackground(FileImageInputStream input, int flags, int index) throws IOException {
        int colors = 2 << (flags & 7);
        if ((flags & 0x80) == 0) {
            return 0;
        }
        if (index >= colors) {
            throw AiUploadFailure.invalid();
        }
        long start = input.getStreamPosition();
        input.seek(start + 3L * index);
        int rgb = 0xff000000 | input.readUnsignedByte() << 16 | input.readUnsignedByte() << 8 | input.readUnsignedByte();
        input.seek(start + 3L * colors);
        return rgb;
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
        if (size < 8) {
            return 1;
        }
        ByteOrder previous = input.getByteOrder();
        try {
            input.setByteOrder(ByteOrder.BIG_ENDIAN);
            input.seek(start);
            int byteOrder = input.readUnsignedShort();
            int prefix = byteOrder == 0x4578 && size >= 14 ? 6 : 0;
            if (prefix != 0) {
                input.seek(start + prefix);
                byteOrder = input.readUnsignedShort();
            }
            if (byteOrder == 0x4949) {
                input.setByteOrder(ByteOrder.LITTLE_ENDIAN);
            } else if (byteOrder != 0x4d4d) {
                return 1;
            }
            if (input.readUnsignedShort() != 42) {
                return 1;
            }
            long directory = input.readUnsignedInt();
            long length = size - prefix;
            if (directory < 8 || directory > length - 2) {
                return 1;
            }
            long firstEntry = start + prefix + directory + 2;
            input.seek(firstEntry - 2);
            int entries = (int) Math.min(1024, Math.min(input.readUnsignedShort(), (length - directory - 2) / 12));
            for (int index = 0; index < entries; index++) {
                input.seek(firstEntry + index * 12L);
                if (input.readUnsignedShort() == 274 && input.readUnsignedShort() == 3 && input.readUnsignedInt() == 1) {
                    int value = input.readUnsignedShort();
                    return value >= 1 && value <= 8 ? value : 1;
                }
            }
            return 1;
        } finally {
            input.setByteOrder(previous);
        }
    }

    static long pixels(int width, int height) {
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
                     int derivativeWidth, int derivativeHeight, int sampleFrames, String transform) {
        ImageInfo(int width, int height, int frames, String derivativeType, long derivativeSize,
                  int derivativeWidth, int derivativeHeight) {
            this(width, height, frames, derivativeType, derivativeSize, derivativeWidth, derivativeHeight, 1, TRANSFORM);
        }
    }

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
    private record Shape(String type, int width, int height, int frames, int x, int y, int orientation,
                         List<AiAnimationStoryboard.Frame> sequence, int background) {
        Shape(String type, int width, int height, int frames, int x, int y, int orientation) {
            this(type, width, height, frames, x, y, orientation, List.of(), 0);
        }
    }
}
