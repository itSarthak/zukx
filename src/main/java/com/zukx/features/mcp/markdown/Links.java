package com.zukx.features.mcp.markdown;

import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

/**
 * The href the editor would store for a link: the frontend keeps only absolute http and https
 * addresses without credentials, written the way the browser's URL parser writes them.
 */
final class Links {
  private Links() {}

  /** The normalised address, or null if the reader would not render it. */
  static String normalize(String href) {
    String url = href.strip().replaceAll("[\\t\\r\\n]", "");
    String lower = url.toLowerCase(Locale.ROOT);
    String scheme =
        lower.startsWith("https://") ? "https" : lower.startsWith("http://") ? "http" : null;
    if (scheme == null) {
      return null;
    }
    int start = scheme.length() + 3;
    int end = start;
    while (end < url.length() && "/?#\\".indexOf(url.charAt(end)) < 0) {
      end++;
    }
    String authority = authority(url.substring(start, end), scheme);
    if (authority == null) {
      return null;
    }
    int hash = url.indexOf('#', end);
    int beforeHash = hash < 0 ? url.length() : hash;
    int question = url.indexOf('?', end);
    boolean query = question >= 0 && question < beforeHash;
    var result = new StringBuilder(scheme).append("://").append(authority);
    result.append(path(url.substring(end, query ? question : beforeHash)));
    if (query) {
      result.append('?');
      encode(url.substring(question + 1, beforeHash), "\"#<>'", result);
    }
    if (hash >= 0) {
      result.append('#');
      encode(url.substring(hash + 1), "\"<>`", result);
    }
    return result.toString();
  }

  private static String authority(String value, String scheme) {
    if (value.contains("@")) {
      return null;
    }
    int bracket = value.lastIndexOf(']');
    int colon = value.indexOf(':', bracket + 1);
    String host = colon < 0 ? value : value.substring(0, colon);
    String port = colon < 0 ? "" : value.substring(colon + 1);
    if (host.startsWith("[")) {
      if (!host.matches("\\[[0-9a-fA-F:.]+]")) {
        return null;
      }
    } else {
      if (host.isEmpty() || host.chars().anyMatch(c -> c <= ' ' || "<>[]^|%:".indexOf(c) >= 0)) {
        return null;
      }
      if (!host.chars().allMatch(c -> c < 128)) {
        try {
          host = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED);
        } catch (IllegalArgumentException invalid) {
          return null;
        }
      }
    }
    host = host.toLowerCase(Locale.ROOT);
    if (port.isEmpty()) {
      return host;
    }
    if (!port.matches("[0-9]{1,5}") || Integer.parseInt(port) > 65_535) {
      return null;
    }
    int number = Integer.parseInt(port);
    return number == (scheme.equals("https") ? 443 : 80) ? host : host + ":" + number;
  }

  /** Backslashes are slashes, dot segments are resolved and an empty path is the root. */
  private static String path(String raw) {
    String[] segments = raw.replace('\\', '/').split("/", -1);
    var kept = new ArrayList<String>();
    for (int i = 1; i < segments.length; i++) {
      String dots = segments[i].toLowerCase(Locale.ROOT).replace("%2e", ".");
      boolean last = i == segments.length - 1;
      if (dots.equals("..")) {
        if (!kept.isEmpty()) {
          kept.removeLast();
        }
        if (last) {
          kept.add("");
        }
      } else if (dots.equals(".")) {
        if (last) {
          kept.add("");
        }
      } else {
        kept.add(segments[i]);
      }
    }
    var path = new StringBuilder("/");
    encode(String.join("/", kept), "\"#<>?`{}^", path);
    return path.toString();
  }

  private static void encode(String value, String reserved, StringBuilder out) {
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if (c <= ' ' || c >= 127 || reserved.indexOf(c) >= 0) {
        out.append('%').append(String.format("%02X", c));
      } else {
        out.append((char) c);
      }
    }
  }
}
