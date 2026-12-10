package com.arte.app.platform.ai.image;

import com.arte.core.utils.media.pic.StaticSvg;

import javax.xml.stream.XMLStreamException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 核对 SVG 和 HEIC 的输入边界，在独立进程中将受支持的文件栅格化为 PNG。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 18:00 ✾
 */
final class AiNativeImageCodec {
    static final String SVG = StaticSvg.MEDIA_TYPE;
    static final String HEIC = "image/heic";
    static final String HEIF = "image/heif";
    private static final Set<String> HEIC_BRANDS = Set.of("heic", "heix", "heim", "heis");
    private static final Set<String> SEQUENCE_BRANDS = Set.of("hevc", "hevx", "hevm", "hevs", "msf1", "avif", "avis");

    private AiNativeImageCodec() {
    }

    static boolean supports(String mediaType) {
        return SVG.equals(mediaType) || HEIC.equals(mediaType) || HEIF.equals(mediaType);
    }

    static Path render(Path source, String mediaType, Path directory, long outputLimit) throws IOException {
        Path output = directory.resolve("decoded.png");
        List<String> command = new ArrayList<>();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            command.addAll(List.of("prlimit", "--as=671088640", "--cpu=8", "--fsize=" + outputLimit, "--"));
        }
        if (SVG.equals(mediaType)) {
            svg(source);
            command.addAll(List.of("rsvg-convert", "--format=png", "--output=" + output, source.toAbsolutePath().toString()));
        } else {
            heic(source);
            command.addAll(List.of("heif-convert", source.toAbsolutePath().toString(), output.toString()));
        }
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("LIBHEIF_PLUGIN_PATH");
        builder.environment().remove("LIBHEIF_SECURITY_LIMITS");
        Process process;
        try {
            process = builder.start();
        } catch (IOException failure) {
            throw AiUploadFailure.codecUnavailable();
        }
        try {
            process.getOutputStream().close();
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                throw AiUploadFailure.limit();
            }
            if (process.exitValue() == 152 || process.exitValue() == 153) {
                throw AiUploadFailure.limit();
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(output)) {
                throw AiUploadFailure.invalid();
            }
            try (Stream<Path> contents = Files.list(directory)) {
                if (contents.anyMatch(path -> !output.equals(path))) {
                    throw AiUploadFailure.invalid();
                }
            }
            if (Files.size(output) > outputLimit) {
                throw AiUploadFailure.limit();
            }
            return output;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw AiUploadFailure.storage();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    static void svg(Path source) throws IOException {
        if (Files.size(source) > StaticSvg.MAX_BYTES) throw AiUploadFailure.limit();
        try (InputStream bytes = Files.newInputStream(source)) {
            StaticSvg.validate(bytes);
        } catch (StaticSvg.LimitExceeded limit) {
            throw AiUploadFailure.limit();
        } catch (XMLStreamException invalid) {
            throw AiUploadFailure.invalid();
        }
    }

    static void heic(Path source) throws IOException {
        if (Files.size(source) > AiImageFiles.MAX_UPLOAD) {
            throw AiUploadFailure.limit();
        }
        ByteBuffer boxes = ByteBuffer.wrap(Files.readAllBytes(source));
        if (boxes.remaining() < 16) {
            throw AiUploadFailure.invalid();
        }
        Box fileType = box(boxes);
        if (!"ftyp".equals(fileType.name()) || fileType.data().remaining() < 8 || fileType.data().remaining() > 4096
                || fileType.data().remaining() % 4 != 0) {
            throw AiUploadFailure.invalid();
        }
        String brand = fourCc(fileType.data());
        boolean still = HEIC_BRANDS.contains(brand);
        if (SEQUENCE_BRANDS.contains(brand)) {
            throw AiUploadFailure.invalid();
        }
        fileType.data().getInt();
        while (fileType.data().hasRemaining()) {
            brand = fourCc(fileType.data());
            if (SEQUENCE_BRANDS.contains(brand)) {
                throw AiUploadFailure.invalid();
            }
            still |= HEIC_BRANDS.contains(brand);
        }
        boolean extents = false;
        int topLevel = 1;
        while (boxes.hasRemaining()) {
            if (++topLevel > 256) {
                throw AiUploadFailure.limit();
            }
            Box current = box(boxes);
            if ("moov".equals(current.name())) {
                throw AiUploadFailure.invalid();
            }
            if ("meta".equals(current.name()) && current.data().remaining() >= 4) {
                current.data().getInt();
                extents |= imageExtents(current.data(), 0);
            }
        }
        if (!still || !extents) {
            throw AiUploadFailure.invalid();
        }
    }

    private static boolean imageExtents(ByteBuffer boxes, int level) {
        boolean found = false;
        int entries = 0;
        while (boxes.hasRemaining()) {
            Box current = box(boxes);
            if (++entries > 256) {
                throw AiUploadFailure.limit();
            }
            if ((level == 0 && "iprp".equals(current.name())) || (level == 1 && "ipco".equals(current.name()))) {
                found |= imageExtents(current.data(), level + 1);
            }
            if (level == 2 && "ispe".equals(current.name())) {
                if (current.data().remaining() != 12) {
                    throw AiUploadFailure.invalid();
                }
                current.data().getInt();
                AiImageDecoder.pixels(current.data().getInt(), current.data().getInt());
                found = true;
            }
        }
        return found;
    }

    private static Box box(ByteBuffer input) {
        if (input.remaining() < 8) {
            throw AiUploadFailure.invalid();
        }
        long size = Integer.toUnsignedLong(input.getInt());
        String name = fourCc(input);
        int header = 8;
        if (size == 1 && input.remaining() >= 8) {
            size = input.getLong();
            header = 16;
        }
        if (size == 0) {
            size = (long) input.remaining() + header;
        }
        if (size < header || size - header > input.remaining()) {
            throw AiUploadFailure.invalid();
        }
        int length = Math.toIntExact(size - header);
        ByteBuffer data = input.slice(input.position(), length);
        input.position(input.position() + length);
        return new Box(name, data);
    }

    private static String fourCc(ByteBuffer input) {
        byte[] bytes = new byte[4];
        input.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    /**
     * ISO 基础媒体文件中的已界定数据盒，用于在调用解码器前复核画布尺寸。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 18:00 ✾
     */
    private record Box(String name, ByteBuffer data) { }
}
