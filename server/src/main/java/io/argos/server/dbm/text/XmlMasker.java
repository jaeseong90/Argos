/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import io.argos.sql.SqlNormalizer;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Masks the literals of an XML document a database produced (docs/21 section 6): a SQL Server
 * showplan ({@code ParameterCompiledValue}, {@code ParameterRuntimeValue} and {@code ConstValue}
 * become {@code ?}; {@code StatementText} and {@code ScalarString} are SQL and go through the SQL
 * normalizer) or a deadlock report (the statement texts of {@code frame} and {@code inputbuf} are
 * element content: every non-blank text node is SQL-normalized). Comments and processing
 * instructions other than the declaration are dropped. A hand-written scanner, no XML parser: no
 * entity expansion, no external access, linear in the document length. Returns null when the
 * document is not well-formed enough to mask safely (an unterminated tag, quote or CDATA section):
 * the caller then keeps nothing.
 */
public final class XmlMasker {

  /** Attributes whose whole value is a literal. */
  private static final Set<String> VALUE_ATTRIBUTES =
      Set.of("ParameterCompiledValue", "ParameterRuntimeValue", "ConstValue", "Value");

  /** Attributes whose value is SQL. */
  private static final Set<String> SQL_ATTRIBUTES =
      Set.of("StatementText", "ScalarString", "ParameterizedText", "Predicate");

  private static final SqlNormalizer NORMALIZER = SqlNormalizer.defaults();

  private XmlMasker() {}

  /**
   * The masked document.
   *
   * @param xml the document (raw)
   * @param dialect the SQL normalizer dialect of the SQL inside
   */
  public static @Nullable String mask(String xml, int dialect) {
    StringBuilder out = new StringBuilder(xml.length());
    int i = 0;
    int length = xml.length();
    while (i < length) {
      int lt = xml.indexOf('<', i);
      if (lt < 0) {
        appendText(out, xml.substring(i), dialect);
        break;
      }
      if (lt > i) {
        appendText(out, xml.substring(i, lt), dialect);
      }
      if (xml.startsWith("<!--", lt)) {
        int end = xml.indexOf("-->", lt + 4);
        if (end < 0) {
          return null;
        }
        i = end + 3;
      } else if (xml.startsWith("<![CDATA[", lt)) {
        int end = xml.indexOf("]]>", lt + 9);
        if (end < 0) {
          return null;
        }
        appendText(out, escape(xml.substring(lt + 9, end)), dialect);
        i = end + 3;
      } else if (xml.startsWith("<?", lt)) {
        int end = xml.indexOf("?>", lt + 2);
        if (end < 0) {
          return null;
        }
        if (xml.startsWith("<?xml ", lt)) {
          out.append(xml, lt, end + 2);
        }
        i = end + 2;
      } else if (xml.startsWith("<!", lt)) {
        // A DOCTYPE or another declaration: dropped (no entity is ever expanded).
        int end = xml.indexOf('>', lt + 2);
        if (end < 0) {
          return null;
        }
        i = end + 1;
      } else {
        int end = tag(xml, lt, out, dialect);
        if (end < 0) {
          return null;
        }
        i = end;
      }
    }
    return out.toString();
  }

  /** Copies the tag at {@code from} with its attributes masked; the index after it, or -1. */
  private static int tag(String xml, int from, StringBuilder out, int dialect) {
    int length = xml.length();
    int start = from;
    int i = from;
    while (i < length) {
      char c = xml.charAt(i);
      if (c == '>') {
        out.append(xml, start, i + 1);
        return i + 1;
      }
      if (c == '=') {
        int nameEnd = i;
        while (nameEnd > start && Character.isWhitespace(xml.charAt(nameEnd - 1))) {
          nameEnd--;
        }
        int nameStart = nameEnd;
        while (nameStart > start && isNameChar(xml.charAt(nameStart - 1))) {
          nameStart--;
        }
        String name = xml.substring(nameStart, nameEnd);
        int q = i + 1;
        while (q < length && Character.isWhitespace(xml.charAt(q))) {
          q++;
        }
        if (q >= length || (xml.charAt(q) != '"' && xml.charAt(q) != '\'')) {
          return -1;
        }
        char quote = xml.charAt(q);
        int close = xml.indexOf(quote, q + 1);
        if (close < 0) {
          return -1;
        }
        out.append(xml, start, q + 1);
        out.append(maskAttribute(name, xml.substring(q + 1, close), dialect));
        out.append(quote);
        start = close + 1;
        i = close + 1;
        continue;
      }
      i++;
    }
    return -1;
  }

  private static String maskAttribute(String name, String value, int dialect) {
    if (VALUE_ATTRIBUTES.contains(name)) {
      return value.isEmpty() ? value : "?";
    }
    if (SQL_ATTRIBUTES.contains(name)) {
      return escape(sql(unescape(value), dialect));
    }
    return value;
  }

  private static void appendText(StringBuilder out, String text, int dialect) {
    if (text.isBlank()) {
      out.append(text);
      return;
    }
    out.append(escape(sql(unescape(text), dialect)));
  }

  /** The normalized SQL of {@code text}, {@code ?} when it cannot be read. */
  static String sql(String text, int dialect) {
    String normalized = NORMALIZER.normalize(text.strip(), dialect);
    if (normalized == null || SqlNormalizer.UNPARSED.equals(normalized)) {
      return "?";
    }
    return normalized;
  }

  private static boolean isNameChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == ':' || c == '-' || c == '.';
  }

  /** Resolves the five predefined entities and numeric character references. */
  static String unescape(String s) {
    if (s.indexOf('&') < 0) {
      return s;
    }
    StringBuilder out = new StringBuilder(s.length());
    int i = 0;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == '&') {
        int semi = s.indexOf(';', i + 1);
        if (semi > i && semi - i <= 10) {
          String entity = s.substring(i + 1, semi);
          String resolved = resolve(entity);
          if (resolved != null) {
            out.append(resolved);
            i = semi + 1;
            continue;
          }
        }
      }
      out.append(c);
      i++;
    }
    return out.toString();
  }

  private static @Nullable String resolve(String entity) {
    String named =
        switch (entity) {
          case "lt" -> "<";
          case "gt" -> ">";
          case "amp" -> "&";
          case "quot" -> "\"";
          case "apos" -> "'";
          default -> null;
        };
    if (named != null) {
      return named;
    }
    try {
      int code;
      if (entity.startsWith("#x") || entity.startsWith("#X")) {
        code = Integer.parseInt(entity.substring(2), 16);
      } else if (entity.startsWith("#")) {
        code = Integer.parseInt(entity.substring(1));
      } else {
        return null;
      }
      return Character.isValidCodePoint(code) ? new String(Character.toChars(code)) : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** Escapes the XML specials of a text or attribute value. */
  static String escape(String s) {
    StringBuilder out = new StringBuilder(s.length() + 16);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '<' -> out.append("&lt;");
        case '>' -> out.append("&gt;");
        case '&' -> out.append("&amp;");
        case '"' -> out.append("&quot;");
        case '\'' -> out.append("&apos;");
        default -> out.append(c);
      }
    }
    return out.toString();
  }
}
