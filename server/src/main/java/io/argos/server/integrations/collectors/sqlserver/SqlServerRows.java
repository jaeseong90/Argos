/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Calendar;
import java.util.TimeZone;
import org.jspecify.annotations.Nullable;

/** Reads of SQL Server result values the collectors share. */
final class SqlServerRows {
  private SqlServerRows() {}

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  /**
   * A {@code datetime} or {@code datetime2} column that the statement turned into UTC ({@link
   * SqlServerSql#utc}), as an instant; null for SQL NULL.
   */
  static @Nullable Instant utc(ResultSet rs, int column) throws SQLException {
    Timestamp t = rs.getTimestamp(column, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
    return t == null ? null : t.toInstant();
  }

  /** Lower-case hex of a binary value ({@code query_hash}), or null. */
  static @Nullable String hex(byte @Nullable [] value) {
    if (value == null) {
      return null;
    }
    char[] out = new char[value.length * 2];
    for (int i = 0; i < value.length; i++) {
      out[2 * i] = HEX[(value[i] >> 4) & 0xf];
      out[2 * i + 1] = HEX[value[i] & 0xf];
    }
    return new String(out);
  }

  /**
   * A 64-bit FNV-1a hash of a binary value as 16 hex digits: {@code plan_handle} is 64 bytes and
   * appears in every row key, the hash keeps the keys short (a collision needs the same query hash
   * and statement offset too).
   */
  static String hash64(byte[] value) {
    long h = 0xcbf29ce484222325L;
    for (byte b : value) {
      h ^= b & 0xff;
      h *= 0x100000001b3L;
    }
    String s = Long.toHexString(h);
    return "0".repeat(16 - s.length()) + s;
  }

  /**
   * The key of a statement row of the plan cache (docs/21 section 2, {@code
   * QueryStatRow.sourceId}): {@code <query_hash>:<hash of plan_handle>:<statement_start_offset>}.
   * The same key comes from a running request, so session samples point at their statistics row.
   */
  static @Nullable String sourceId(
      byte @Nullable [] queryHash, byte @Nullable [] planHandle, long startOffset) {
    if (queryHash == null || planHandle == null) {
      return null;
    }
    return hex(queryHash) + ":" + hash64(planHandle) + ":" + startOffset;
  }

  /** A text cut to {@code limit} characters (the statements read one more to tell). */
  static @Nullable String cut(@Nullable String text, int limit) {
    if (text == null) {
      return null;
    }
    return redact(text.length() > limit ? text.substring(0, limit) : text);
  }

  private static final java.util.regex.Pattern SECRET_LITERAL =
      java.util.regex.Pattern.compile(
          "(?i)\\b(PASSWORD|SECRET|OLD_PASSWORD)(\\s*=\\s*)N?'(?:[^']|'')*'?");

  /**
   * The text with the literals of {@code PASSWORD = '...'}, {@code OLD_PASSWORD = '...'} and {@code
   * SECRET = '...'} replaced by {@code '****'} (CREATE or ALTER LOGIN, CREATE CREDENTIAL, CREATE
   * ... KEY). SQL Server already hides such statements in its views; this is the second line of
   * defense: a password never leaves the collector, masked or not.
   */
  static @Nullable String redact(@Nullable String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    String upper = text.toUpperCase(java.util.Locale.ROOT);
    if (!upper.contains("PASSWORD") && !upper.contains("SECRET")) {
      return text;
    }
    return SECRET_LITERAL.matcher(text).replaceAll("$1$2'****'");
  }

  /** Whether the statement cut the text ({@code limit} + 1 characters came back). */
  static boolean wasCut(@Nullable String text, int limit) {
    return text != null && text.length() > limit;
  }
}
