package com.zukx.features.media;

import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.helpers.DefaultHandler;

final class ImageValidation {
  static final long MAX_BYTES = 8L * 1024 * 1024;
  private static final String SVG = "http://www.w3.org/2000/svg";
  private static final Map<String, String> FORMATS =
      Map.of("image/png", "png", "image/jpeg", "jpg", "image/gif", "gif", "image/svg+xml", "svg");
  private static final Set<String> SVG_TAGS =
      Set.of(
          "svg",
          "g",
          "defs",
          "title",
          "desc",
          "path",
          "rect",
          "circle",
          "ellipse",
          "line",
          "polyline",
          "polygon",
          "text",
          "tspan",
          "linearGradient",
          "radialGradient",
          "stop",
          "clipPath");
  private static final Set<String> SVG_ATTRIBUTES =
      Set.of(
          "id",
          "viewBox",
          "preserveAspectRatio",
          "width",
          "height",
          "x",
          "y",
          "x1",
          "y1",
          "x2",
          "y2",
          "cx",
          "cy",
          "fx",
          "fy",
          "r",
          "rx",
          "ry",
          "d",
          "points",
          "transform",
          "fill",
          "fill-rule",
          "stroke",
          "stroke-width",
          "stroke-linecap",
          "stroke-linejoin",
          "stroke-dasharray",
          "stroke-dashoffset",
          "clip-path",
          "opacity",
          "fill-opacity",
          "stroke-opacity",
          "offset",
          "stop-color",
          "stop-opacity",
          "gradientUnits",
          "gradientTransform",
          "font-size",
          "font-family",
          "text-anchor");

  private ImageValidation() {}

  static String format(String mime) {
    return FORMATS.get(mime);
  }

  static long requireImage(Path path, String mime) throws IOException {
    long size = Files.size(path);
    if (size > MAX_BYTES) {
      throw new WebApplicationException(413);
    }
    if (size == 0 || mime == null || !FORMATS.containsKey(mime)) {
      throw new WebApplicationException(422);
    }
    try {
      if (mime.equals("image/svg+xml")) {
        requireSvg(path);
      } else {
        try (var input = ImageIO.createImageInputStream(path.toFile())) {
          var readers = ImageIO.getImageReaders(input);
          if (!readers.hasNext()) {
            throw new WebApplicationException(422);
          }
          var reader = readers.next();
          try {
            String decoded = reader.getFormatName().toLowerCase(Locale.ROOT).replace("jpeg", "jpg");
            if (!decoded.equals(format(mime))) {
              throw new WebApplicationException(422);
            }
            reader.setInput(input);
            long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
            if (pixels > 24_000_000 || reader.read(0) == null) {
              throw new WebApplicationException(422);
            }
          } finally {
            reader.dispose();
          }
        }
      }
      return size;
    } catch (Exception invalid) {
      throw new WebApplicationException(422);
    }
  }

  private static void requireSvg(Path path) throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    var parser = factory.newDocumentBuilder();
    parser.setErrorHandler(new DefaultHandler());
    var document = parser.parse(path.toFile());
    if (!"svg".equals(document.getDocumentElement().getLocalName())) {
      throw new WebApplicationException(422);
    }
    inspect(document, 0);
  }

  private static void inspect(Node node, int depth) {
    if (depth > 60 || node.getNodeType() == Node.PROCESSING_INSTRUCTION_NODE) {
      throw new WebApplicationException(422);
    }
    if (node instanceof Element element) {
      if (!SVG.equals(element.getNamespaceURI()) || !SVG_TAGS.contains(element.getLocalName())) {
        throw new WebApplicationException(422);
      }
      var attributes = element.getAttributes();
      for (int i = 0; i < attributes.getLength(); i++) {
        Node item = attributes.item(i);
        if ("xmlns".equals(item.getNodeName()) && SVG.equals(item.getNodeValue())) {
          continue;
        }
        if (item.getNamespaceURI() != null || !SVG_ATTRIBUTES.contains(item.getNodeName())) {
          throw new WebApplicationException(422);
        }
        String value = item.getNodeValue().toLowerCase(Locale.ROOT);
        if (value.contains("\\")
            || (value.contains("url") && !value.matches("url\\(#[a-z0-9_-]+\\)"))) {
          throw new WebApplicationException(422);
        }
      }
    }
    for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
      inspect(child, depth + 1);
    }
  }
}
