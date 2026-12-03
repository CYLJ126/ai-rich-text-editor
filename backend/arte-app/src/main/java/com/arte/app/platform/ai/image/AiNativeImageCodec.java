package com.arte.app.platform.ai.image;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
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
    static final String SVG = "image/svg+xml";
    static final String HEIC = "image/heic";
    static final String HEIF = "image/heif";
    private static final String SVG_NAMESPACE = "http://www.w3.org/2000/svg";
    private static final int SVG_BYTES = 1024 * 1024;
    private static final Set<String> SVG_ELEMENTS = Set.of("svg", "g", "path", "rect", "circle", "ellipse", "line",
            "polyline", "polygon", "text", "tspan", "title", "desc", "defs", "linearGradient", "radialGradient", "stop");
    private static final Set<String> SVG_ATTRIBUTES = Set.of("id", "version", "viewBox", "width", "height", "preserveAspectRatio",
            "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r", "rx", "ry", "d", "points", "transform", "fill", "fill-opacity",
            "fill-rule", "stroke", "stroke-width", "stroke-opacity", "stroke-linecap", "stroke-linejoin", "stroke-dasharray",
            "stroke-dashoffset", "stroke-miterlimit", "opacity", "font-family", "font-size", "font-style", "font-weight",
            "text-anchor", "dominant-baseline", "dx", "dy", "gradientUnits", "gradientTransform", "spreadMethod", "fx", "fy",
            "fr", "offset", "stop-color", "stop-opacity");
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
        if (Files.size(source) > SVG_BYTES) {
            throw AiUploadFailure.limit();
        }
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try (InputStream bytes = Files.newInputStream(source)) {
            XMLStreamReader xml = factory.createXMLStreamReader(bytes);
            try {
                int depth = 0;
                int elements = 0;
                while (xml.hasNext()) {
                    int event = xml.next();
                    if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE
                            || event == XMLStreamConstants.PROCESSING_INSTRUCTION) {
                        throw AiUploadFailure.invalid();
                    }
                    if (event == XMLStreamConstants.END_ELEMENT) {
                        depth--;
                    }
                    if (event != XMLStreamConstants.START_ELEMENT) {
                        continue;
                    }
                    if (++depth > 32 || ++elements > 2048) {
                        throw AiUploadFailure.limit();
                    }
                    String kind = xml.getLocalName();
                    if (!SVG_NAMESPACE.equals(xml.getNamespaceURI()) || !SVG_ELEMENTS.contains(kind)
                            || ("svg".equals(kind) != (depth == 1))) {
                        throw AiUploadFailure.invalid();
                    }
                    if (depth == 1) {
                        svgDimensions(xml);
                    }
                    if (xml.getAttributeCount() > 30) {
                        throw AiUploadFailure.limit();
                    }
                    for (int index = 0; index < xml.getAttributeCount(); index++) {
                        String namespace = xml.getAttributeNamespace(index);
                        String attribute = xml.getAttributeLocalName(index);
                        String value = xml.getAttributeValue(index);
                        if ((namespace != null && !namespace.isEmpty()) || !SVG_ATTRIBUTES.contains(attribute)
                                || value.indexOf('\\') >= 0 || value.length() > 32_768) {
                            throw AiUploadFailure.invalid();
                        }
                        if (value.toLowerCase(Locale.ROOT).contains("url")
                                && (!("fill".equals(attribute) || "stroke".equals(attribute))
                                || !value.matches("url\\(#[A-Za-z_][A-Za-z0-9_.-]*\\)"))) {
                            throw AiUploadFailure.invalid();
                        }
                    }
                }
                if (elements == 0) {
                    throw AiUploadFailure.invalid();
                }
            } finally {
                xml.close();
            }
        } catch (javax.xml.stream.XMLStreamException | NumberFormatException invalid) {
            throw AiUploadFailure.invalid();
        }
    }

    private static void svgDimensions(XMLStreamReader xml) {
        String width = xml.getAttributeValue(null, "width");
        String height = xml.getAttributeValue(null, "height");
        String box = xml.getAttributeValue(null, "viewBox");
        if ((width == null || height == null) && box == null) {
            throw AiUploadFailure.invalid();
        }
        double boxWidth = 0;
        double boxHeight = 0;
        if (box != null) {
            String[] values = box.trim().split("[\\s,]+");
            if (values.length != 4 || !Double.isFinite(Double.parseDouble(values[0]))
                    || !Double.isFinite(Double.parseDouble(values[1]))) {
                throw AiUploadFailure.invalid();
            }
            boxWidth = dimension(values[2]);
            boxHeight = dimension(values[3]);
        }
        double imageWidth = width == null ? boxWidth : dimension(width.replaceFirst("px$", ""));
        double imageHeight = height == null ? boxHeight : dimension(height.replaceFirst("px$", ""));
        AiImageDecoder.pixels((int) Math.ceil(imageWidth), (int) Math.ceil(imageHeight));
    }

    private static double dimension(String value) {
        double number = Double.parseDouble(value);
        if (!Double.isFinite(number) || number <= 0 || number > 8192) {
            throw AiUploadFailure.limit();
        }
        return number;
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
