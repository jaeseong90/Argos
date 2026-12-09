/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The body template of a templated webhook channel (16 §8.8, SEC-127, ADR-0011 C-318): literal text
 * with {@code {{name}}} and {@code {{name|N}}} (the value cut to N code points, 1 to 4,096) and
 * nothing else: no conditions, loops, functions, expressions, includes or raw output. Spaces are
 * allowed inside the braces. Every pair of opening braces must start a well-formed tag; there is no
 * way to write them literally. A stray pair of closing braces is literal text.
 *
 * <p>Every value is escaped for the channel's format before it is placed ({@link Format}); the
 * template itself is operator text and is sent as written. A small hand-written renderer: no
 * template library, so no logic can be injected (C-318).
 *
 * <p>Variables ({@link #VARIABLES}): the SEC-39 list of 12 §5.5 ({@link
 * AlertNotification#VARIABLES}), {@code labels.<key>}, and {@code title}, {@code text}, {@code
 * kind}, {@code state}, {@code event_id}, {@code items_count}, {@code omitted}, {@code items_text}.
 * Collected raw text (SQL, URLs, exception messages) is never a variable.
 */
public final class BodyTemplate {

  /** Longest template, bytes of UTF-8 (C-318). */
  public static final int MAX_TEMPLATE_BYTES = 8 * 1024;

  /** Longest rendered body, bytes of UTF-8 (C-318). */
  public static final int MAX_RENDERED_BYTES = 16 * 1024;

  /** Largest {@code |N}. */
  public static final int MAX_TRUNCATE = 4096;

  /** The variables a template may use besides {@code labels.<key>} (16 §8.8). */
  public static final Set<String> VARIABLES = variables();

  /** A variable name (16 §8.8). */
  private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_.]{0,63}");

  /** The inside of a tag: a name and an optional cut. */
  private static final Pattern TAG =
      Pattern.compile("\\s*([^\\s|{}]+)\\s*(?:\\|\\s*([0-9]{1,5})\\s*)?");

  /** The longest value of a variable at send time, code points (caps the rendered size). */
  static final Map<String, Integer> VALUE_CAPS =
      Map.of(
          "title", 256,
          "text", 1024,
          "items_text", 2048,
          "link", 2048,
          "ack_link", 2048,
          "runbook", 2048);

  /** The cap of every other variable. */
  static final int DEFAULT_CAP = 256;

  /** The format of a channel's body and its escaping of values (16 §8.8). */
  public enum Format {
    /** JSON: values only inside string literals, JSON string escaping. */
    JSON("json", "application/json; charset=utf-8"),
    /** {@code application/x-www-form-urlencoded}: UTF-8 percent encoding. */
    FORM("form", "application/x-www-form-urlencoded; charset=utf-8"),
    /** Plain text: control and bidirectional control characters removed. */
    TEXT("text", "text/plain; charset=utf-8");

    private final String wire;
    private final String mediaType;

    Format(String wire, String mediaType) {
      this.wire = wire;
      this.mediaType = mediaType;
    }

    /** The API name ({@code json}, {@code form}, {@code text}). */
    public String wire() {
      return wire;
    }

    /** The {@code Content-Type} of a request. */
    public String mediaType() {
      return mediaType;
    }

    /** The format of an API name. */
    public static java.util.Optional<Format> of(String value) {
      if (value == null) {
        return java.util.Optional.empty();
      }
      String v = value.strip().toLowerCase(Locale.ROOT);
      for (Format f : values()) {
        if (f.wire.equals(v)) {
          return java.util.Optional.of(f);
        }
      }
      return java.util.Optional.empty();
    }
  }

  /** A template that cannot be saved; {@link #getMessage()} is the 422 detail reason. */
  public static final class InvalidTemplateException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    InvalidTemplateException(String reason) {
      super(reason);
    }

    /** The reason code ({@code invalid_syntax}, {@code unknown_variable:<name>}, ...). */
    public String reason() {
      return getMessage();
    }
  }

  private sealed interface Part permits Literal, Variable {}

  private record Literal(String text) implements Part {}

  private record Variable(String name, int cut) implements Part {}

  private final List<Part> parts;
  private final Format format;

  private BodyTemplate(List<Part> parts, Format format) {
    this.parts = List.copyOf(parts);
    this.format = format;
  }

  /**
   * Parses a template; checks the syntax, the size and the variable names only (the save check is
   * {@link #check}).
   *
   * @throws InvalidTemplateException {@code required}, {@code too_long}, {@code invalid_syntax} or
   *     {@code unknown_variable:<name>}
   */
  public static BodyTemplate parse(String template, Format format) {
    Objects.requireNonNull(format, "format");
    if (template == null || template.isEmpty()) {
      throw new InvalidTemplateException("required");
    }
    if (template.getBytes(StandardCharsets.UTF_8).length > MAX_TEMPLATE_BYTES) {
      throw new InvalidTemplateException("too_long");
    }
    List<Part> parts = new ArrayList<>();
    int at = 0;
    while (at < template.length()) {
      int open = template.indexOf("{{", at);
      if (open < 0) {
        parts.add(new Literal(template.substring(at)));
        break;
      }
      if (open > at) {
        parts.add(new Literal(template.substring(at, open)));
      }
      int close = template.indexOf("}}", open + 2);
      if (close < 0) {
        throw new InvalidTemplateException("invalid_syntax");
      }
      String inside = template.substring(open + 2, close);
      Matcher m = TAG.matcher(inside);
      if (!m.matches()) {
        throw new InvalidTemplateException("invalid_syntax");
      }
      String name = m.group(1);
      if (!NAME.matcher(name).matches()) {
        throw new InvalidTemplateException("invalid_syntax");
      }
      if (!known(name)) {
        throw new InvalidTemplateException("unknown_variable:" + name);
      }
      int cut = 0;
      if (m.group(2) != null) {
        cut = Integer.parseInt(m.group(2));
        if (cut < 1 || cut > MAX_TRUNCATE) {
          throw new InvalidTemplateException("invalid_syntax");
        }
      }
      parts.add(new Variable(name, cut));
      at = close + 2;
    }
    return new BodyTemplate(parts, format);
  }

  /** Whether {@code name} is a variable a template may use. */
  public static boolean known(String name) {
    if (VARIABLES.contains(name)) {
      return true;
    }
    return name.startsWith("labels.") && name.length() > "labels.".length();
  }

  /** The variable names the template uses, in order, once each. */
  public Set<String> variableNames() {
    Set<String> names = new LinkedHashSet<>();
    for (Part p : parts) {
      if (p instanceof Variable v) {
        names.add(v.name());
      }
    }
    return names;
  }

  /** The format. */
  public Format format() {
    return format;
  }

  /**
   * Renders with {@code values}: each value is cut to its cap ({@link #VALUE_CAPS}) and the tag's
   * {@code |N}, then escaped for the format. A variable without a value renders as nothing.
   *
   * @throws InvalidTemplateException {@code rendered_too_long} above {@link #MAX_RENDERED_BYTES}
   */
  public String render(Map<String, String> values) {
    StringBuilder sb = new StringBuilder(256);
    for (Part p : parts) {
      if (p instanceof Literal l) {
        sb.append(l.text());
      } else if (p instanceof Variable v) {
        String value = values.get(v.name());
        if (value == null) {
          continue;
        }
        value = cut(value, cap(v.name()));
        if (v.cut() > 0) {
          value = cut(value, v.cut());
        }
        sb.append(escape(value, format));
      }
    }
    String out = sb.toString();
    if (out.getBytes(StandardCharsets.UTF_8).length > MAX_RENDERED_BYTES) {
      throw new InvalidTemplateException("rendered_too_long");
    }
    return out;
  }

  /**
   * The save check of 16 §8.8: renders with hostile sample values (quotes, backslashes, line
   * breaks, {@code {{x}}}, {@code </script>}, U+2028, U+202E) and with every value at its longest
   * (a 4 KiB string cut by its cap and {@code |N}), and checks the format (a JSON body parses and
   * every variable is inside a string literal; a form body parses) and the size.
   *
   * @throws InvalidTemplateException {@code invalid_json}, {@code variable_outside_string}, {@code
   *     invalid_form} or {@code rendered_too_long}
   */
  public void check() {
    Set<String> names = variableNames();
    // 1. The format holds with hostile values.
    Map<String, String> hostile = new java.util.HashMap<>();
    for (String n : names) {
      hostile.put(n, HOSTILE);
    }
    String rendered = render(hostile);
    if (format == Format.JSON) {
      checkJson(names, rendered);
    } else if (format == Format.FORM) {
      checkForm(rendered);
    }
    // 2. The size holds with every value at its longest.
    Map<String, String> longest = new java.util.HashMap<>();
    String big = "x".repeat(4096);
    for (String n : names) {
      longest.put(n, big);
    }
    render(longest);
  }

  /** The hostile sample value of the save check (16 §8.8). */
  static final String HOSTILE =
      "\"'\\\\\n\r\t{{x}}</script><b>&amp;%25+=&a=b\u2028\u2029\u202e\u0000\u001f";

  private void checkJson(Set<String> names, String rendered) {
    tools.jackson.databind.json.JsonMapper json =
        tools.jackson.databind.json.JsonMapper.builder().build();
    try {
      json.readTree(rendered);
    } catch (RuntimeException e) {
      throw new InvalidTemplateException(
          outsideString(names) ? "variable_outside_string" : "invalid_json");
    }
    // Every variable inside a string: render each with a marker and find it inside a string only.
    Map<String, String> markers = new java.util.HashMap<>();
    int i = 0;
    for (String n : names) {
      markers.put(n, "ArgosVar" + i + "Mark");
      i++;
    }
    String marked = render(markers);
    tools.jackson.databind.JsonNode tree;
    try {
      tree = json.readTree(marked);
    } catch (RuntimeException e) {
      throw new InvalidTemplateException("variable_outside_string");
    }
    StringBuilder strings = new StringBuilder();
    collectStrings(tree, strings);
    String inside = strings.toString();
    for (String marker : markers.values()) {
      if (count(marked, marker) != count(inside, marker)) {
        throw new InvalidTemplateException("variable_outside_string");
      }
    }
  }

  /** Whether the template parses as JSON with every variable as a number (a non-string place). */
  private boolean outsideString(Set<String> names) {
    if (names.isEmpty()) {
      return false;
    }
    StringBuilder sb = new StringBuilder();
    for (Part p : parts) {
      if (p instanceof Literal l) {
        sb.append(l.text());
      } else {
        sb.append('0');
      }
    }
    try {
      tools.jackson.databind.json.JsonMapper.builder().build().readTree(sb.toString());
      return true;
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static void collectStrings(tools.jackson.databind.JsonNode node, StringBuilder out) {
    if (node.isString()) {
      out.append(node.asString()).append('\u0001');
    } else if (node.isObject()) {
      for (Map.Entry<String, tools.jackson.databind.JsonNode> e : node.properties()) {
        out.append(e.getKey()).append('\u0001');
        collectStrings(e.getValue(), out);
      }
    } else if (node.isArray()) {
      for (tools.jackson.databind.JsonNode child : node) {
        collectStrings(child, out);
      }
    }
  }

  private static int count(String text, String needle) {
    int n = 0;
    int at = text.indexOf(needle);
    while (at >= 0) {
      n++;
      at = text.indexOf(needle, at + needle.length());
    }
    return n;
  }

  /** A form body parses: {@code name=value} pairs joined by {@code &}, valid percent escapes. */
  private static void checkForm(String rendered) {
    String body = rendered.strip();
    if (body.isEmpty()) {
      throw new InvalidTemplateException("invalid_form");
    }
    for (String pair : body.split("&", -1)) {
      if (pair.isEmpty()) {
        continue;
      }
      for (int i = 0; i < pair.length(); i++) {
        char c = pair.charAt(i);
        if (c == '%') {
          if (i + 2 >= pair.length()
              || Character.digit(pair.charAt(i + 1), 16) < 0
              || Character.digit(pair.charAt(i + 2), 16) < 0) {
            throw new InvalidTemplateException("invalid_form");
          }
          i += 2;
        } else if (c <= 0x20 || c >= 0x7f) {
          throw new InvalidTemplateException("invalid_form");
        }
      }
    }
  }

  static int cap(String name) {
    return VALUE_CAPS.getOrDefault(name, DEFAULT_CAP);
  }

  /** The first {@code max} code points of {@code s}. */
  static String cut(String s, int max) {
    if (s.codePointCount(0, s.length()) <= max) {
      return s;
    }
    return s.substring(0, s.offsetByCodePoints(0, max));
  }

  /** {@code value} escaped for {@code format} (16 §8.8). */
  public static String escape(String value, Format format) {
    return switch (format) {
      case JSON -> jsonEscape(value);
      case FORM -> formEscape(value);
      case TEXT -> textClean(value);
    };
  }

  /**
   * JSON string escaping: {@code "} and {@code \}, U+0000 to U+001F, U+2028, U+2029, {@code <},
   * {@code >} and {@code &} as {@code \}{@code uXXXX}.
   */
  static String jsonEscape(String value) {
    StringBuilder sb = new StringBuilder(value.length() + 16);
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        default -> {
          if (c < 0x20 || c == '\u2028' || c == '\u2029' || c == '<' || c == '>' || c == '&') {
            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.toString();
  }

  /** UTF-8 percent encoding of everything outside the RFC 3986 unreserved characters. */
  static String formEscape(String value) {
    StringBuilder sb = new StringBuilder(value.length() * 3);
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '.'
          || c == '_'
          || c == '~') {
        sb.append((char) c);
      } else {
        sb.append('%')
            .append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
            .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
      }
    }
    return sb.toString();
  }

  /**
   * Plain text: C0 control characters except line feed and tab, DEL and the bidirectional controls
   * U+202A to U+202E and U+2066 to U+2069 removed.
   */
  static String textClean(String value) {
    StringBuilder sb = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if ((c < 0x20 && c != '\n' && c != '\t')
          || c == 0x7f
          || (c >= '\u202a' && c <= '\u202e')
          || (c >= '\u2066' && c <= '\u2069')) {
        continue;
      }
      sb.append(c);
    }
    return sb.toString();
  }

  private static Set<String> variables() {
    Set<String> v = new LinkedHashSet<>(AlertNotification.VARIABLES);
    v.addAll(
        List.of(
            "title", "text", "kind", "state", "event_id", "items_count", "omitted", "items_text"));
    return java.util.Collections.unmodifiableSet(v);
  }
}
