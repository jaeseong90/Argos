/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Write classification of SQL statements (10 §20.1 "쓰기 SQL 판정", ADR-0011 C-311): the first keyword
 * of the normalized text decides, so a statement is classified once per {@code sql_id} and kept as
 * one class in a small cache (two bits of a {@code long} next to the id: the "1 byte per sqlId" of
 * 10 §20.1). Reads only the normalized, literal-free text of the {@code SQL} dictionary (SEC-35).
 *
 * <ul>
 *   <li>Write: {@code INSERT}, {@code UPDATE}, {@code DELETE}, {@code MERGE}, {@code UPSERT},
 *       {@code REPLACE}, {@code CALL}, {@code EXEC}/{@code EXECUTE}, the JDBC call escape (a text
 *       that starts with a curly brace, such as <code>&#123;call</code>), DDL ({@code CREATE},
 *       {@code ALTER}, {@code DROP}, {@code TRUNCATE}, {@code RENAME}, {@code COMMENT}, {@code
 *       GRANT}, {@code REVOKE}), procedural blocks ({@code BEGIN}, {@code DECLARE}), {@code SELECT
 *       ... FOR UPDATE} and {@code ... FOR SHARE} (also {@code FOR NO KEY UPDATE}, {@code FOR KEY
 *       SHARE}), and a {@code WITH} query that contains {@code INSERT}, {@code UPDATE}, {@code
 *       DELETE} or {@code MERGE}.
 *   <li>Write as well: a text the normalizer could not handle ({@code <unparsed>}), any other
 *       placeholder text ({@code <...>}) and an id whose text is unknown: missing a real write
 *       would be worse (10 §20.1).
 *   <li>Read: everything else ({@code SELECT}, {@code SET}, {@code SHOW}, {@code VALUES}, ...).
 * </ul>
 *
 * <p>The cache is direct mapped ({@value #CACHE_SLOTS} slots, created at the first use, never on
 * the premain thread): an entry is {@code (sqlId & ~3) | class}, written with one atomic store, so
 * a reader never sees an id with another id's class. A collision only evicts; the class is read
 * again from the dictionary.
 */
public final class SqlWrites {
  /** Cache slots (a power of two). */
  static final int CACHE_SLOTS = 8192;

  private static final long CLASS_MASK = 3L;
  private static final long READ = 1L;
  private static final long WRITE = 2L;

  private static final String[] WRITE_KEYWORDS = {
    "INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT", "REPLACE", "CALL", "EXEC", "EXECUTE",
    "CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME", "COMMENT", "GRANT", "REVOKE", "BEGIN",
    "DECLARE"
  };

  /** The normalized text of an id ({@code Dictionary.text}); null when unknown. */
  public interface Texts {
    String text(long sqlId);
  }

  private final Texts texts;
  private final AtomicReference<AtomicLongArray> cache = new AtomicReference<AtomicLongArray>();

  public SqlWrites(Texts texts) {
    this.texts = texts;
  }

  /** True when the statement of {@code sqlId} writes (see the class comment). Never throws. */
  public boolean writes(long sqlId) {
    try {
      AtomicLongArray slots = slots();
      int index = index(sqlId);
      long entry = slots.get(index);
      long key = sqlId & ~CLASS_MASK;
      if (entry != 0L && (entry & ~CLASS_MASK) == key) {
        return (entry & CLASS_MASK) == WRITE;
      }
      boolean writes = classify(sqlId == 0L ? null : texts.text(sqlId));
      slots.lazySet(index, key | (writes ? WRITE : READ));
      return writes;
    } catch (Throwable t) {
      return true;
    }
  }

  private AtomicLongArray slots() {
    AtomicLongArray slots = cache.get();
    if (slots == null) {
      AtomicLongArray created = new AtomicLongArray(CACHE_SLOTS);
      slots = cache.compareAndSet(null, created) ? created : cache.get();
    }
    return slots;
  }

  private static int index(long sqlId) {
    long h = sqlId ^ (sqlId >>> 29) ^ (sqlId >>> 47);
    return (int) (h & (CACHE_SLOTS - 1));
  }

  /** The class of a normalized statement text: true for a write (null: unknown, a write). */
  public static boolean classify(String text) {
    if (text == null) {
      return true;
    }
    int n = text.length();
    int i = 0;
    while (i < n && (Character.isWhitespace(text.charAt(i)) || text.charAt(i) == '(')) {
      i++;
    }
    if (i >= n) {
      return false;
    }
    char first = text.charAt(i);
    if (first == '{' || first == '<') {
      // JDBC call escape {call ..} / {?= call ..}, or a placeholder (<unparsed>, ...).
      return true;
    }
    int start = i;
    while (i < n && isWordChar(text.charAt(i))) {
      i++;
    }
    if (i == start) {
      return false;
    }
    String keyword = text.substring(start, i).toUpperCase(Locale.ROOT);
    if (keyword.equals("BEGIN") && transactionControl(text, i)) {
      // BEGIN, BEGIN TRAN(SACTION), BEGIN WORK: transaction control, not a PL/SQL block.
      return false;
    }
    for (String write : WRITE_KEYWORDS) {
      if (write.equals(keyword)) {
        return true;
      }
    }
    String upper = text.toUpperCase(Locale.ROOT);
    if (keyword.equals("WITH")
        && (hasWord(upper, "INSERT")
            || hasWord(upper, "UPDATE")
            || hasWord(upper, "DELETE")
            || hasWord(upper, "MERGE"))) {
      return true;
    }
    if (keyword.equals("SELECT") || keyword.equals("WITH")) {
      return lockingRead(upper);
    }
    return false;
  }

  /** The word after {@code BEGIN} (from {@code from}) opens a transaction, or there is none. */
  private static boolean transactionControl(String text, int from) {
    int start = skipSpaces(text, from);
    int end = start;
    while (end < text.length() && isWordChar(text.charAt(end))) {
      end++;
    }
    String next = text.substring(start, end).toUpperCase(Locale.ROOT);
    return next.isEmpty()
        || next.equals("TRAN")
        || next.equals("TRANSACTION")
        || next.equals("WORK")
        || next.equals("DISTRIBUTED")
        || next.equals("ISOLATION")
        || next.equals("DEFERRED")
        || next.equals("IMMEDIATE")
        || next.equals("EXCLUSIVE");
  }

  /** {@code FOR UPDATE}, {@code FOR SHARE}, {@code FOR NO KEY UPDATE}, {@code FOR KEY SHARE}. */
  private static boolean lockingRead(String upper) {
    int from = 0;
    while (true) {
      int at = wordAt(upper, "FOR", from);
      if (at < 0) {
        return false;
      }
      int next = skipSpaces(upper, at + 3);
      if (upper.startsWith("UPDATE", next)
          || upper.startsWith("SHARE", next)
          || upper.startsWith("NO KEY UPDATE", next)
          || upper.startsWith("KEY SHARE", next)) {
        return true;
      }
      from = at + 3;
    }
  }

  private static boolean hasWord(String upper, String word) {
    return wordAt(upper, word, 0) >= 0;
  }

  /** Index of {@code word} as a whole word in {@code upper} from {@code from}, else -1. */
  private static int wordAt(String upper, String word, int from) {
    int at = upper.indexOf(word, from);
    while (at >= 0) {
      boolean before = at == 0 || !isWordChar(upper.charAt(at - 1));
      int end = at + word.length();
      boolean after = end >= upper.length() || !isWordChar(upper.charAt(end));
      if (before && after) {
        return at;
      }
      at = upper.indexOf(word, at + 1);
    }
    return -1;
  }

  private static int skipSpaces(String text, int from) {
    int i = from;
    while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
      i++;
    }
    return i;
  }

  private static boolean isWordChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }
}
