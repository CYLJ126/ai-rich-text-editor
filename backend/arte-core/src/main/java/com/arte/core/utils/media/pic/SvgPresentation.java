package com.arte.core.utils.media.pic;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static com.arte.core.utils.media.pic.StaticSvg.invalid;

/**
 * Presentation features allowed for SVG attachments displayed as images.
 */
final class SvgPresentation {
    private static final int MAX_STYLE_LENGTH = 32_768;
    private static final String XLINK = "http://www.w3.org/1999/xlink";
    private static final Set<String> METADATA_NAMESPACES = Set.of(
            "http://www.w3.org/1999/02/22-rdf-syntax-ns#", "http://creativecommons.org/ns#",
            "http://purl.org/dc/elements/1.1/", "http://www.inkscape.org/namespaces/inkscape",
            "http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd");
    private static final Set<String> ELEMENTS = Set.of("metadata", "style", "symbol", "use", "textPath", "pattern", "marker", "image", "a",
            "filter", "feBlend", "feColorMatrix", "feComponentTransfer", "feComposite", "feConvolveMatrix",
            "feDiffuseLighting", "feDisplacementMap", "feDistantLight", "feDropShadow", "feFlood", "feFuncA", "feFuncB",
            "feFuncG", "feFuncR", "feGaussianBlur", "feMerge", "feMergeNode", "feMorphology", "feOffset", "fePointLight",
            "feSpecularLighting", "feSpotLight", "feTile", "feTurbulence");
    private static final Set<String> ATTRIBUTES = Set.of("class", "alignment-baseline", "baseline-shift", "direction",
            "display", "visibility", "overflow", "vector-effect", "paint-order", "shape-rendering", "text-rendering",
            "color-rendering", "color-interpolation", "color-interpolation-filters", "font-variant", "font-stretch",
            "letter-spacing", "word-spacing", "text-decoration", "textLength", "lengthAdjust", "writing-mode",
            "unicode-bidi", "rotate", "startOffset", "method", "spacing", "side", "pathLength",
            "patternUnits", "patternContentUnits", "patternTransform", "markerUnits", "markerWidth", "markerHeight",
            "refX", "refY", "orient", "mask-type", "filterUnits", "primitiveUnits", "in", "in2", "result", "mode",
            "operator", "values", "stdDeviation", "edgeMode", "order", "kernelMatrix", "divisor", "bias", "targetX",
            "targetY", "kernelUnitLength", "preserveAlpha", "flood-color", "flood-opacity", "lighting-color",
            "surfaceScale", "diffuseConstant", "specularConstant", "specularExponent", "azimuth", "elevation", "z",
            "pointsAtX", "pointsAtY", "pointsAtZ", "limitingConeAngle", "scale", "xChannelSelector", "yChannelSelector",
            "k1", "k2", "k3", "k4", "radius", "tableValues", "slope", "intercept", "amplitude", "exponent",
            "baseFrequency", "numOctaves", "seed", "stitchTiles", "enable-background", "focusable", "aria-labelledby",
            "aria-describedby");
    private static final Set<String> CSS_ATTRIBUTES = Set.of("style", "fill", "stroke", "clip-path", "mask", "filter",
            "marker", "marker-start", "marker-mid", "marker-end");
    private static final Set<String> LINK_ELEMENTS = Set.of("use", "textPath", "linearGradient", "radialGradient", "pattern",
            "filter");
    private static final Set<String> NAVIGATION = Set.of("href", "target", "rel", "ping", "download", "hreflang", "referrerpolicy", "type");
    private static final Set<String> XLINK_NAVIGATION = Set.of("href", "show", "actuate", "type", "role", "arcrole");
    private static final Set<String> CSS_FUNCTIONS = Set.of("rgb", "rgba", "hsl", "hsla", "hwb", "lab", "lch", "oklab",
            "oklch", "color", "color-mix", "var", "calc", "min", "max", "clamp", "matrix", "matrix3d", "translate",
            "translatex", "translatey", "translatez", "translate3d", "scale", "scalex", "scaley", "scalez", "scale3d",
            "rotate", "rotatex", "rotatey", "rotatez", "rotate3d", "skew", "skewx", "skewy", "perspective", "blur",
            "brightness", "contrast", "drop-shadow", "grayscale", "hue-rotate", "invert", "opacity", "saturate", "sepia",
            "circle", "ellipse", "inset", "polygon", "path", "rect", "xywh", "linear-gradient", "radial-gradient",
            "conic-gradient", "repeating-linear-gradient", "repeating-radial-gradient", "repeating-conic-gradient",
            "is", "where", "not", "has", "nth-child", "nth-last-child", "nth-of-type", "nth-last-of-type", "lang");
    private static final String FRAGMENT = "#[\\p{L}\\p{N}_.:-]+";
    private static final Pattern LOCAL_LINK = Pattern.compile(FRAGMENT);
    private static final Pattern LOCAL_URL = Pattern.compile("\\s*([\"']?)" + FRAGMENT + "\\1\\s*\\)");
    private static final Pattern FUNCTION = Pattern.compile("(?<![\\w-])([-a-zA-Z][\\w-]*+)\\s*\\(");
    private static final Pattern LENGTH = Pattern.compile(
            "([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)(px|in|cm|mm|q|pt|pc)?");

    private SvgPresentation() {
    }

    static boolean supportsElement(String namespace, String name) {
        return StaticSvg.NAMESPACE.equals(namespace) && ELEMENTS.contains(name) || metadataNamespace(namespace);
    }

    static boolean navigationAttribute(String namespace, String name) {
        return (namespace == null || namespace.isEmpty()) ? NAVIGATION.contains(name)
                : XLINK.equals(namespace) && XLINK_NAVIGATION.contains(name);
    }

    static boolean validateAttribute(String elementNamespace, String element, String namespace, String name, String value)
            throws XMLStreamException {
        boolean svgElement = StaticSvg.NAMESPACE.equals(elementNamespace);
        if (svgElement && "image".equals(element) && "href".equals(name)
                && (namespace == null || namespace.isEmpty() || XLINK.equals(namespace))) {
            validateEmbeddedImage(value);
            return true;
        }
        if (svgElement && (name.equals("d") || name.equals("points")) && (namespace == null || namespace.isEmpty())) {
            if (value.length() > StaticSvg.MAX_BYTES) throw new StaticSvg.LimitExceeded();
            return true;
        }
        if (value.length() > MAX_STYLE_LENGTH || name.toLowerCase(Locale.ROOT).startsWith("on")) throw invalid();
        if (XMLConstants.XML_NS_URI.equals(namespace)) {
            return "space".equals(name) || "lang".equals(name);
        }
        if (namespace != null && !namespace.isEmpty() && !XLINK.equals(namespace)) return metadataNamespace(namespace);
        if ("href".equals(name)) {
            if (!svgElement || !LINK_ELEMENTS.contains(element) || !LOCAL_LINK.matcher(value.trim()).matches())
                throw invalid();
            return true;
        }
        if (XLINK.equals(namespace)) return false;
        if (CSS_ATTRIBUTES.contains(name)) {
            validateCss(value);
            return true;
        }
        if ("type".equals(name)) return !"style".equals(element) || "text/css".equalsIgnoreCase(value.strip());
        return ATTRIBUTES.contains(name) || metadataNamespace(elementNamespace);
    }

    private static void validateEmbeddedImage(String value) throws XMLStreamException {
        if (value.length() > StaticSvg.MAX_BYTES) throw new StaticSvg.LimitExceeded();
        int delimiter = value.indexOf(',');
        if (delimiter < 0) throw invalid();
        String format = switch (value.substring(0, delimiter).toLowerCase(Locale.ROOT)) {
            case "data:image/png;base64" -> "png";
            case "data:image/jpeg;base64" -> "jpeg";
            default -> throw invalid();
        };
        try {
            byte[] bytes = Base64.getDecoder().decode(value.substring(delimiter + 1).replaceAll("[\\t\\n\\r ]", ""));
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) throw invalid();
                var reader = readers.next();
                try {
                    if (!format.equalsIgnoreCase(reader.getFormatName())) throw invalid();
                    reader.setInput(input, true, true);
                    StaticSvg.checkImageSize(reader.getWidth(0), reader.getHeight(0));
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    static void validateStylesheet(XMLStreamReader xml) throws XMLStreamException {
        StringBuilder css = new StringBuilder();
        while (xml.hasNext()) {
            switch (xml.next()) {
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> {
                    if (css.length() + xml.getTextLength() > MAX_STYLE_LENGTH) throw new StaticSvg.LimitExceeded();
                    css.append(xml.getText());
                }
                case XMLStreamConstants.COMMENT -> {
                }
                case XMLStreamConstants.END_ELEMENT -> {
                    validateCss(css.toString());
                    return;
                }
                default -> throw invalid();
            }
        }
        throw invalid();
    }

    private static void validateCss(String css) throws XMLStreamException {
        // Reject escapes and at-rules, then inspect function tokens with comments removed.
        if (css.indexOf('\\') >= 0 || css.indexOf('@') >= 0) throw invalid();
        StringBuilder plain = new StringBuilder(css.length());
        int start = 0;
        for (int comment = css.indexOf("/*"); comment >= 0; comment = css.indexOf("/*", start)) {
            plain.append(css, start, comment);
            plain.append(' ');
            int end = css.indexOf("*/", comment + 2);
            if (end < 0) throw invalid();
            start = end + 2;
        }
        plain.append(css, start, css.length());
        var function = FUNCTION.matcher(plain);
        while (function.find()) {
            String name = function.group(1).toLowerCase(Locale.ROOT);
            if ("url".equals(name)) {
                if (!LOCAL_URL.matcher(plain).region(function.end(), plain.length()).lookingAt()) throw invalid();
            } else if (!CSS_FUNCTIONS.contains(name)) {
                throw invalid();
            }
        }
    }

    static double pixels(String length) {
        var size = LENGTH.matcher(length);
        if (!size.matches()) throw new NumberFormatException(length);
        String unit = size.group(2);
        double multiplier = switch (unit == null ? "px" : unit) {
            case "in" -> 96;
            case "cm" -> 96 / 2.54;
            case "mm" -> 96 / 25.4;
            case "q" -> 96 / 101.6;
            case "pt" -> 96 / 72.0;
            case "pc" -> 16;
            default -> 1;
        };
        return StaticSvg.dimension(Double.parseDouble(size.group(1)) * multiplier);
    }

    private static boolean metadataNamespace(String namespace) {
        return namespace != null && METADATA_NAMESPACES.contains(namespace);
    }
}
