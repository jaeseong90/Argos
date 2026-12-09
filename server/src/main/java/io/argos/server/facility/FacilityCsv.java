/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.facility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The CSV of the facility import (docs/25 section 3.4): RFC 4180 (comma separator, double quotes
 * with doubled quotes inside, CRLF or LF, line breaks inside quoted fields), an optional UTF-8 byte
 * order mark, a header row naming the columns in any order. Pure parsing: the meaning of a row is
 * the importer's.
 */
public final class FacilityCsv {

  private FacilityCsv() {}

  /** The columns, in the documented order. */
  public static final List<String> COLUMNS =
      List.of("site", "room", "rack", "u_start", "u_size", "face", "entity", "label", "kind");

  /** Columns a header must name. */
  public static final Set<String> REQUIRED = Set.of("site", "room", "rack", "u_start", "face");

  /** Characters of one field at most (longer fields are refused by the row rules). */
  public static final int MAX_FIELD = 1024;

  /** A refused file: {@code reason} is {@code missing_column}, {@code unknown_column}, ... */
  public static final class CsvException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String reason;

    public CsvException(String reason) {
      super(reason, null, false, false);
      this.reason = reason;
    }

    public String reason() {
      return reason;
    }
  }

  /**
   * One data row.
   *
   * @param line the data row number (1 = the first row after the header)
   * @param values column to value (stripped; absent columns are empty)
   */
  public record Row(int line, Map<String, String> values) {

    public String get(String column) {
      return values.getOrDefault(column, "");
    }
  }

  /**
   * Parses the file.
   *
   * @param maxRows the data rows allowed
   * @throws CsvException {@code empty}, {@code missing_column:<name>}, {@code
   *     unknown_column:<name>}, {@code duplicate_column:<name>}, {@code unterminated_quote}, {@code
   *     too_many_rows}
   */
  public static List<Row> parse(String text, int maxRows) {
    String s = text.startsWith("﻿") ? text.substring(1) : text;
    List<List<String>> records = records(s, Integer.MAX_VALUE);
    // Skip blank lines before the header.
    int i = 0;
    while (i < records.size() && blank(records.get(i))) {
      i++;
    }
    if (i >= records.size()) {
      throw new CsvException("empty");
    }
    List<String> header = new ArrayList<>();
    for (String h : records.get(i)) {
      String name = h.strip().toLowerCase(Locale.ROOT);
      if (!COLUMNS.contains(name)) {
        throw new CsvException("unknown_column:" + cut(name));
      }
      if (header.contains(name)) {
        throw new CsvException("duplicate_column:" + name);
      }
      header.add(name);
    }
    for (String r : COLUMNS) {
      if (REQUIRED.contains(r) && !header.contains(r)) {
        throw new CsvException("missing_column:" + r);
      }
    }
    List<Row> rows = new ArrayList<>();
    int line = 0;
    for (int k = i + 1; k < records.size(); k++) {
      List<String> rec = records.get(k);
      if (blank(rec)) {
        continue;
      }
      line++;
      if (line > maxRows) {
        throw new CsvException("too_many_rows");
      }
      Map<String, String> values = new LinkedHashMap<>();
      for (int c = 0; c < header.size(); c++) {
        values.put(header.get(c), c < rec.size() ? rec.get(c).strip() : "");
      }
      if (rec.size() > header.size()) {
        values.put("_extra", "true");
      }
      rows.add(new Row(line, values));
    }
    return rows;
  }

  private static boolean blank(List<String> rec) {
    for (String f : rec) {
      if (!f.isBlank()) {
        return false;
      }
    }
    return true;
  }

  private static String cut(String s) {
    return s.length() > 32 ? s.substring(0, 32) : s;
  }

  /** The records of the text (at most {@code max}; one more ends parsing). */
  static List<List<String>> records(String s, int max) {
    List<List<String>> out = new ArrayList<>();
    List<String> rec = new ArrayList<>();
    StringBuilder f = new StringBuilder();
    boolean quoted = false;
    boolean wasQuoted = false;
    int n = s.length();
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      if (quoted) {
        if (c == '"') {
          if (i + 1 < n && s.charAt(i + 1) == '"') {
            f.append('"');
            i++;
          } else {
            quoted = false;
          }
        } else if (f.length() < MAX_FIELD + 1) {
          f.append(c);
        }
        continue;
      }
      switch (c) {
        case '"' -> {
          if (f.length() == 0 && !wasQuoted) {
            quoted = true;
            wasQuoted = true;
          } else if (f.length() < MAX_FIELD + 1) {
            f.append(c);
          }
        }
        case ',' -> {
          rec.add(f.toString());
          f.setLength(0);
          wasQuoted = false;
        }
        case '\r' -> {
          // CRLF or a lone CR ends the record.
          if (i + 1 < n && s.charAt(i + 1) == '\n') {
            i++;
          }
          rec.add(f.toString());
          f.setLength(0);
          wasQuoted = false;
          out.add(rec);
          rec = new ArrayList<>();
          if (out.size() >= max) {
            return out;
          }
        }
        case '\n' -> {
          rec.add(f.toString());
          f.setLength(0);
          wasQuoted = false;
          out.add(rec);
          rec = new ArrayList<>();
          if (out.size() >= max) {
            return out;
          }
        }
        default -> {
          if (f.length() < MAX_FIELD + 1) {
            f.append(c);
          }
        }
      }
    }
    if (quoted) {
      throw new CsvException("unterminated_quote");
    }
    if (f.length() > 0 || !rec.isEmpty()) {
      rec.add(f.toString());
      out.add(rec);
    }
    return out;
  }
}
