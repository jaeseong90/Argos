/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.ingest.hash.Xxh3;
import io.argos.sql.SqlDialect;
import io.argos.sql.SqlNormalizer;
import io.argos.sql.SqlTokenizer;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The query signature of Database Monitoring (docs/21 section 2, ADR-0011 C-297, C-306): the text a
 * database reports for a statement is masked and normalized by the agent's SQL normalizer ({@code
 * io.argos.sql.SqlNormalizer}: literals to {@code ?}, comments and whitespace folded, {@code IN}
 * lists collapsed), then signature-normalized so that the database's own spelling of the bind
 * markers does not split a query:
 *
 * <ul>
 *   <li>bind markers {@code $1}, {@code :1}, {@code ?1}, {@code @P0}, {@code :name}, {@code @name}
 *       become {@code ?} (system variables {@code @@name} and PostgreSQL casts {@code ::type}
 *       stay);
 *   <li>the parameter declaration head of a parameterized SQL Server batch ({@code (@P0
 *       nvarchar(4000),@P1 int)SELECT ...}) is removed;
 *   <li>the result is normalized again (a list of markers that became {@code ?} collapses like the
 *       agent's {@code IN (?)});
 *   <li>case is kept.
 * </ul>
 *
 * The signature is {@code xxh3_64} of the UTF-8 bytes of that text (the server's {@link Xxh3}, 0
 * mapped to 1: 0 is the "other queries" row). The agent's statement {@code SELECT * FROM t WHERE a
 * = ?} and PostgreSQL's {@code SELECT * FROM t WHERE a = $1} have the same signature. A text the
 * normalizer cannot read safely is {@link #UNPARSED}: the raw text is never kept or returned.
 */
public final class SqlSignatures {

  /** Characters of a stored query text (docs/21 section 6; longer ones are cut and marked). */
  public static final int MAX_TEXT = 16_384;

  /** The text of a statement the normalizer could not read. */
  public static final String UNPARSED = SqlNormalizer.UNPARSED;

  /** The longest statement keyword kept as the command. */
  private static final int MAX_COMMAND = 32;

  private static final SqlNormalizer NORMALIZER = SqlNormalizer.defaults();

  private SqlSignatures() {}

  /**
   * One signed statement.
   *
   * @param signature the query signature (never 0)
   * @param text the masked, signature-normalized text, at most {@link #MAX_TEXT} characters
   * @param truncated whether the text is incomplete (the database or this class cut it)
   * @param command the statement's first keyword in upper case ({@code SELECT}, {@code WITH}, ...),
   *     or empty
   * @param unparsed whether the normalizer could not read the text ({@link #UNPARSED})
   */
  public record Signed(
      long signature, String text, boolean truncated, String command, boolean unparsed) {}

  /** The normalizer dialect of a vendor. */
  public static int dialect(DatabaseIdentity.@Nullable Vendor vendor) {
    return vendor == null ? SqlDialect.UNKNOWN : SqlDialect.of(vendor.key());
  }

  /**
   * Signs {@code raw}.
   *
   * @param raw the statement as the database returned it (raw, never kept)
   * @param dialect {@link #dialect}
   * @param truncatedByDatabase whether the database cut the text
   * @param unparsedKey what makes an unreadable text's signature unique within its database (the
   *     entity and the statistics row), so that two unreadable statements are not one query
   */
  public static Signed sign(
      String raw, int dialect, boolean truncatedByDatabase, String unparsedKey) {
    String text = signatureText(raw, dialect);
    if (UNPARSED.equals(text)) {
      long signature = Xxh3.hash64("unparsed\u0000" + unparsedKey);
      return new Signed(signature, UNPARSED, truncatedByDatabase, "", true);
    }
    boolean cut = text.length() > MAX_TEXT;
    String kept = cut ? cut(text) : text;
    // The signature is of the whole normalized text: a cut stored text does not merge queries.
    boolean truncated = truncatedByDatabase || cut || NORMALIZER.truncated(raw);
    return new Signed(Xxh3.hash64(text), kept, truncated, command(text), false);
  }

  /** The signature of an already signature-normalized text ({@link #signatureText}). */
  public static long signature(String signatureText) {
    return Xxh3.hash64(signatureText);
  }

  /** The signature-normalized text of {@code raw} (see the class comment), or {@link #UNPARSED}. */
  public static String signatureText(@Nullable String raw, int dialect) {
    if (raw == null) {
      return UNPARSED;
    }
    String normalized = NORMALIZER.normalize(raw, dialect);
    if (normalized == null || UNPARSED.equals(normalized)) {
      return UNPARSED;
    }
    String unified = unifyMarkers(normalized, dialect);
    if (unified == null) {
      return UNPARSED;
    }
    if (unified.equals(normalized)) {
      return normalized;
    }
    String again = NORMALIZER.normalize(unified, dialect);
    return again == null || again.isEmpty() ? UNPARSED : again;
  }

  /**
   * {@code normalized} with every bind marker as {@code ?} and without a SQL Server declaration
   * head, or null when it cannot be read.
   */
  static @Nullable String unifyMarkers(String normalized, int dialect) {
    try {
      int length = normalized.length();
      long budget = (long) SqlNormalizer.BUDGET_PER_CHAR * length + SqlNormalizer.BUDGET_BASE;
      SqlTokenizer tokens = new SqlTokenizer(normalized, 0, length, dialect, true, false, budget);
      StringBuilder out = new StringBuilder(length);
      int copied = 0;
      int index = 0;
      int depth = 0;
      boolean inHead = false;
      int kind;
      while ((kind = tokens.next()) != SqlTokenizer.END) {
        int start = tokens.start();
        int end = tokens.end();
        if (index == 0 && kind == SqlTokenizer.SYMBOL && normalized.charAt(start) == '(') {
          inHead = true;
          depth = 1;
        } else if (inHead) {
          if (index == 1
              && !(kind == SqlTokenizer.NAMED_MARKER
                  && normalized.charAt(start) == '@'
                  && !normalized.startsWith("@@", start))) {
            inHead = false;
          } else if (kind == SqlTokenizer.SYMBOL && normalized.charAt(start) == '(') {
            depth++;
          } else if (kind == SqlTokenizer.SYMBOL && normalized.charAt(start) == ')') {
            depth--;
            if (depth == 0) {
              // The declaration head ends here: drop it and the space after it.
              inHead = false;
              copied = end;
              while (copied < length && normalized.charAt(copied) == ' ') {
                copied++;
              }
              out.setLength(0);
            }
          }
        }
        if (!inHead && (kind == SqlTokenizer.MARKER || kind == SqlTokenizer.NAMED_MARKER)) {
          if (isBindMarker(normalized, start, end)) {
            out.append(normalized, copied, start).append('?');
            copied = end;
          }
        }
        index++;
      }
      if (inHead) {
        // An unterminated head is not one: keep the text as it is.
        return normalized;
      }
      out.append(normalized, copied, length);
      String result = out.toString().trim();
      return result.isEmpty() ? null : result;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static boolean isBindMarker(String text, int start, int end) {
    char first = text.charAt(start);
    if (first == '?') {
      return true;
    }
    if (first == '@') {
      return !text.startsWith("@@", start);
    }
    if (first == ':') {
      // PostgreSQL casts read as "::" then ":type".
      return start == 0 || text.charAt(start - 1) != ':';
    }
    if (first == '$') {
      return end > start + 1;
    }
    return false;
  }

  /** The first keyword of a normalized text in upper case, or empty. */
  static String command(String text) {
    int i = 0;
    int length = text.length();
    while (i < length && (text.charAt(i) == ' ' || text.charAt(i) == '(')) {
      i++;
    }
    int start = i;
    while (i < length && i - start < MAX_COMMAND && isAsciiLetter(text.charAt(i))) {
      i++;
    }
    return text.substring(start, i).toUpperCase(Locale.ROOT);
  }

  private static boolean isAsciiLetter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  /** {@code text} cut to {@link #MAX_TEXT} characters, never inside a surrogate pair. */
  static String cut(String text) {
    int end = MAX_TEXT;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end);
  }

  /** The unsigned decimal of a signature (API and log form). */
  public static String format(long signature) {
    return Long.toUnsignedString(signature);
  }

  /**
   * The signature of an unsigned decimal.
   *
   * @throws IllegalArgumentException when {@code text} is not one
   */
  public static long parse(String text) {
    if (text == null || text.isEmpty() || text.length() > 20) {
      throw new IllegalArgumentException("not an unsigned 64-bit decimal");
    }
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) < '0' || text.charAt(i) > '9') {
        throw new IllegalArgumentException("not an unsigned 64-bit decimal");
      }
    }
    return Long.parseUnsignedLong(text);
  }
}
