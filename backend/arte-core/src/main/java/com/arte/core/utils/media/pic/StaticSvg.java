package com.arte.core.utils.media.pic;

import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks the static SVG subset shared by image upload pipelines.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/10 14:17 ✾
 *
 */
public final class StaticSvg {
    public static final String MEDIA_TYPE = "image/svg+xml";
    public static final int MAX_BYTES = 1024 * 1024;
    static final String NAMESPACE = "http://www.w3.org/2000/svg";
    private static final int MAX_EDGE = 8192;
    private static final long MAX_PIXELS = 16_000_000L;
    private static final int MAX_ATTRIBUTES = 40;
    private static final Set<String> ELEMENTS = Set.of("svg", "g", "path", "rect", "circle", "ellipse", "line",
            "polyline", "polygon", "text", "tspan", "title", "desc", "defs", "linearGradient", "radialGradient",
            "stop", "clipPath", "mask");
    private static final Set<String> ATTRIBUTES = Set.of("id", "version", "viewBox", "width", "height", "preserveAspectRatio",
            "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r", "rx", "ry", "d", "points", "transform", "fill", "fill-opacity",
            "fill-rule", "stroke", "stroke-width", "stroke-opacity", "stroke-linecap", "stroke-linejoin", "stroke-dasharray",
            "stroke-dashoffset", "stroke-miterlimit", "opacity", "font-family", "font-size", "font-style", "font-weight",
            "text-anchor", "dominant-baseline", "dx", "dy", "gradientUnits", "gradientTransform", "spreadMethod", "fx", "fy",
            "fr", "offset", "stop-color", "stop-opacity", "clip-path", "clip-rule", "clipPathUnits", "mask", "maskUnits",
            "maskContentUnits", "color", "role", "aria-label", "aria-hidden");
    private static final Set<String> REFERENCE_ATTRIBUTES = Set.of("fill", "stroke", "clip-path", "mask");
    private static final Pattern LOCAL_REFERENCE = Pattern.compile("url\\(#[A-Za-z_][A-Za-z0-9_.-]*\\)");

    private StaticSvg() {
    }

    public static void validate(InputStream source) throws XMLStreamException {
        validate(source, false, false);
    }

    public static void validateForDisplay(InputStream source) throws XMLStreamException {
        validate(source, true, false);
    }

    public static byte[] removeNavigationForDisplay(byte[] source) throws XMLStreamException {
        if (source.length > MAX_BYTES) throw new LimitExceeded();
        if (!validate(new ByteArrayInputStream(source), true, true)) return source;
        try {
            var parser = DocumentBuilderFactory.newDefaultNSInstance();
            parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var document = parser.newDocumentBuilder().parse(new ByteArrayInputStream(source));
            var anchors = document.getElementsByTagNameNS(NAMESPACE, "a");
            for (int index = 0; index < anchors.getLength(); index++) {
                var attributes = anchors.item(index).getAttributes();
                for (int attribute = attributes.getLength() - 1; attribute >= 0; attribute--) {
                    var node = attributes.item(attribute);
                    if (SvgPresentation.navigationAttribute(node.getNamespaceURI(), node.getLocalName())) {
                        attributes.removeNamedItemNS(node.getNamespaceURI(), node.getLocalName());
                    }
                }
            }
            var serializers = TransformerFactory.newDefaultInstance();
            serializers.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            serializers.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            serializers.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
            var serializer = serializers.newTransformer();
            serializer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            serializer.setOutputProperty(OutputKeys.VERSION, document.getXmlVersion());
            var output = new ByteArrayOutputStream(source.length);
            serializer.transform(new DOMSource(document), new StreamResult(output));
            byte[] cleaned = output.toByteArray();
            if (cleaned.length > MAX_BYTES) throw new LimitExceeded();
            validateForDisplay(new ByteArrayInputStream(cleaned));
            return cleaned;
        } catch (ParserConfigurationException | SAXException | IOException | TransformerException failure) {
            throw new XMLStreamException("Could not remove SVG navigation", failure);
        }
    }

    private static XMLInputFactory inputFactory() {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory;
    }

    private static boolean validate(InputStream source, boolean forDisplay, boolean allowNavigation) throws XMLStreamException {
        XMLStreamReader xml = inputFactory().createXMLStreamReader(source);
        try {
            int depth = 0;
            int elements = 0;
            boolean hasNavigation = false;
            while (xml.hasNext()) {
                switch (xml.next()) {
                    case XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE,
                         XMLStreamConstants.PROCESSING_INSTRUCTION -> throw invalid();
                    case XMLStreamConstants.END_ELEMENT -> depth--;
                    case XMLStreamConstants.START_ELEMENT -> {
                        if (++depth > 32 || ++elements > 2048 || xml.getAttributeCount() > MAX_ATTRIBUTES) {
                            throw new LimitExceeded();
                        }
                        hasNavigation |= validateElement(xml, depth, forDisplay, allowNavigation);
                        if (forDisplay && NAMESPACE.equals(xml.getNamespaceURI()) && "style".equals(xml.getLocalName())) {
                            SvgPresentation.validateStylesheet(xml);
                            depth--;
                        }
                    }
                    default -> {
                    }
                }
            }
            if (elements == 0) throw invalid();
            return hasNavigation;
        } finally {
            xml.close();
        }
    }

    private static boolean validateElement(XMLStreamReader xml, int depth, boolean forDisplay, boolean allowNavigation) throws XMLStreamException {
        String kind = xml.getLocalName();
        String elementNamespace = xml.getNamespaceURI();
        boolean standard = NAMESPACE.equals(elementNamespace) && ELEMENTS.contains(kind);
        boolean root = NAMESPACE.equals(elementNamespace) && "svg".equals(kind);
        if ((depth == 1 && !root) || (!standard && !(forDisplay && SvgPresentation.supportsElement(elementNamespace, kind)))
                || (root && depth != 1 && !forDisplay)) {
            throw invalid();
        }
        if (depth == 1) validateDimensions(xml, forDisplay);
        boolean anchor = forDisplay && NAMESPACE.equals(elementNamespace) && "a".equals(kind);
        boolean hasNavigation = false;
        for (int index = 0; index < xml.getAttributeCount(); index++) {
            String namespace = xml.getAttributeNamespace(index);
            String name = xml.getAttributeLocalName(index);
            String value = xml.getAttributeValue(index);
            if (anchor && SvgPresentation.navigationAttribute(namespace, name)) {
                if (!allowNavigation) throw invalid();
                hasNavigation = true;
                continue;
            }
            if (forDisplay && SvgPresentation.validateAttribute(elementNamespace, kind, namespace, name, value))
                continue;
            if ((namespace != null && !namespace.isEmpty()) || !ATTRIBUTES.contains(name)
                    || value.indexOf('\\') >= 0 || value.length() > 32_768) {
                throw invalid();
            }
            if (value.toLowerCase(Locale.ROOT).contains("url")
                    && (!REFERENCE_ATTRIBUTES.contains(name) || !LOCAL_REFERENCE.matcher(value.strip()).matches())) {
                throw invalid();
            }
        }
        return hasNavigation;
    }

    private static void validateDimensions(XMLStreamReader xml, boolean forDisplay) throws XMLStreamException {
        String width = xml.getAttributeValue(null, "width");
        String height = xml.getAttributeValue(null, "height");
        String viewBox = xml.getAttributeValue(null, "viewBox");
        if ((width == null || height == null) && viewBox == null) throw invalid();
        double boxWidth = 0;
        double boxHeight = 0;
        try {
            if (viewBox != null) {
                String[] values = viewBox.strip().split("[\\s,]+");
                if (values.length != 4 || !Double.isFinite(Double.parseDouble(values[0]))
                        || !Double.isFinite(Double.parseDouble(values[1]))) throw invalid();
                boxWidth = dimension(values[2]);
                boxHeight = dimension(values[3]);
            }
            double imageWidth = viewportDimension(width, boxWidth, forDisplay);
            double imageHeight = viewportDimension(height, boxHeight, forDisplay);
            checkImageSize(imageWidth, imageHeight);
        } catch (NumberFormatException failure) {
            throw invalid();
        }
    }

    private static double viewportDimension(String value, double viewBoxSize, boolean forDisplay) throws XMLStreamException {
        if (value == null) return viewBoxSize;
        String length = value.strip();
        if (length.endsWith("%")) {
            if (viewBoxSize == 0) throw invalid();
            return dimension(length.substring(0, length.length() - 1)) * viewBoxSize / 100;
        }
        return forDisplay ? SvgPresentation.pixels(length) : dimension(length.replaceFirst("px$", ""));
    }

    private static double dimension(String value) {
        return dimension(Double.parseDouble(value));
    }

    static double dimension(double number) {
        if (!Double.isFinite(number) || number <= 0 || number > MAX_EDGE) throw new LimitExceeded();
        return number;
    }

    static void checkImageSize(double width, double height) {
        if (width <= 0 || height <= 0 || width > MAX_EDGE || height > MAX_EDGE
                || Math.ceil(width) * Math.ceil(height) > MAX_PIXELS) {
            throw new LimitExceeded();
        }
    }

    static XMLStreamException invalid() {
        return new XMLStreamException("Invalid static SVG");
    }

    public static final class LimitExceeded extends RuntimeException {
    }
}
