/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.ndm.metrics.CounterMath;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Evaluates a resolved profile against a device (docs/24 section 4.1): reads the scalars with GET
 * and each table's columns with GETBULK (columns of another table with the same row index are read
 * with them), then computes every metric. Values of collected strings are never logged.
 *
 * <p>Raw values: a number type is its number; an OCTET STRING whose trimmed text is a decimal
 * number is that number (PROFILES R2); an OID is its dotted text. Comparisons of {@code filter},
 * {@code status_map} and {@code value_map} use the trimmed raw text.
 */
public final class ProfileEvaluator {

  /** Longest input a label or metadata {@code extract} runs on. */
  public static final int MAX_EXTRACT_INPUT = 1024;

  /** ENTITY-SENSOR-MIB EntitySensorDataScale to the power of ten (RFC 3433; exa before peta). */
  private static final Map<Integer, Integer> SENSOR_SCALE =
      Map.ofEntries(
          Map.entry(1, -24),
          Map.entry(2, -21),
          Map.entry(3, -18),
          Map.entry(4, -15),
          Map.entry(5, -12),
          Map.entry(6, -9),
          Map.entry(7, -6),
          Map.entry(8, -3),
          Map.entry(9, 0),
          Map.entry(10, 3),
          Map.entry(11, 6),
          Map.entry(12, 9),
          Map.entry(13, 12),
          Map.entry(14, 18),
          Map.entry(15, 15),
          Map.entry(16, 21),
          Map.entry(17, 24));

  private static final Pattern DECIMAL = Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)");

  private static final Map<String, Integer> STATUS =
      Map.of("ok", 0, "warning", 1, "critical", 2, "unknown", 3);

  /**
   * One series value.
   *
   * @param name the metric name
   * @param labels the labels
   * @param kind gauge or counter
   * @param unit the unit, or null
   * @param value the value (a counter's increase)
   */
  public record SeriesValue(
      String name,
      Map<String, String> labels,
      MetricKind kind,
      @Nullable String unit,
      double value) {}

  /**
   * The outcome of one evaluation.
   *
   * @param values the series values
   * @param noSuchObject metric names whose OIDs the device does not have
   * @param duplicates series a later definition produced again (dropped)
   * @param truncated a table read stopped at the varbind limit or the budget
   * @param budgetExceeded the budget ended before every table was read
   */
  public record Output(
      List<SeriesValue> values,
      List<String> noSuchObject,
      List<String> duplicates,
      boolean truncated,
      boolean budgetExceeded) {}

  /**
   * Per-device memory of the stateful rules: counter baselines, {@code change_count} last values,
   * {@code down_after_up} rows seen up and parts seen present. Bounded by the series of the device.
   */
  public static final class State {
    private final Map<String, CounterBase> counters = new HashMap<>();
    private final Map<String, String> lastText = new HashMap<>();
    private final Set<String> everUp = new HashSet<>();
    private final Set<String> present = new HashSet<>();

    /** Forgets counter baselines (the device restarted). */
    public void resetCounters() {
      counters.clear();
      lastText.clear();
    }

    /** Number of remembered entries (resource accounting). */
    public int size() {
      return counters.size() + lastText.size() + everUp.size() + present.size();
    }
  }

  /** A counter's previous raw value: its number and, for integer types, its exact bits. */
  private record CounterBase(double value, long bits, boolean integer) {}

  private ProfileEvaluator() {}

  /**
   * Evaluates {@code profile}.
   *
   * @param session the device session
   * @param state the device's memory
   * @param varBindLimit varbinds the table reads may use in total
   * @param rotation how many tables to rotate the read order by (docs/24 section 5.4)
   * @param outOfTime whether the budget has ended (checked between tables)
   */
  public static Output evaluate(
      ResolvedProfile profile,
      SnmpSession session,
      State state,
      int varBindLimit,
      int rotation,
      BooleanSupplier outOfTime)
      throws SnmpException {
    List<SeriesValue> out = new ArrayList<>();
    Set<String> missing = new LinkedHashSet<>();
    List<String> duplicates = new ArrayList<>();
    Set<String> seriesSeen = new HashSet<>();
    boolean truncated = false;
    boolean budget = false;
    // Scalars.
    List<Oid> scalars = profile.scalarOids();
    Map<Oid, SnmpValue> scalarValues = new HashMap<>();
    if (!scalars.isEmpty()) {
      for (VarBind vb : session.get(scalars)) {
        scalarValues.put(vb.oid(), vb.value());
      }
    }
    // Tables, grouped by table OID in profile order.
    Map<Oid, List<MetricDef>> byTable = new LinkedHashMap<>();
    for (MetricDef m : profile.metrics()) {
      if (m.isTable()) {
        byTable.computeIfAbsent(m.table(), k -> new ArrayList<>()).add(m);
      }
    }
    List<Oid> order = new ArrayList<>(byTable.keySet());
    if (!order.isEmpty() && rotation > 0) {
      java.util.Collections.rotate(order, -(rotation % order.size()));
    }
    Map<Oid, SnmpTable> tables = new HashMap<>();
    Map<Oid, SnmpTable> lookups = new HashMap<>();
    int left = varBindLimit;
    for (Oid table : order) {
      if (outOfTime.getAsBoolean() || left <= 0) {
        budget = budget || outOfTime.getAsBoolean();
        truncated = truncated || left <= 0;
        break;
      }
      Set<Oid> columns = new LinkedHashSet<>();
      for (MetricDef m : byTable.get(table)) {
        columns.addAll(m.columns());
        if (m.transform() == MetricDef.Transform.ENTITY_SENSOR) {
          columns.add(table.append(1, 1));
          columns.add(table.append(1, 2));
          columns.add(table.append(1, 3));
        }
        for (LabelDef l : m.labels().values()) {
          if (l.lookupColumn() != null) {
            columns.remove(l.lookupColumn());
          }
        }
      }
      SnmpTable t = session.bulkTable(new ArrayList<>(columns), left);
      left -= cells(t);
      truncated |= t.truncated();
      tables.put(table, t);
      for (MetricDef m : byTable.get(table)) {
        for (LabelDef l : m.labels().values()) {
          Oid lc = l.lookupColumn();
          if (lc != null && !lookups.containsKey(lc) && left > 0) {
            SnmpTable lt = session.bulkTable(List.of(lc), left);
            left -= cells(lt);
            truncated |= lt.truncated();
            lookups.put(lc, lt);
          }
        }
      }
    }
    for (MetricDef m : profile.metrics()) {
      int before = out.size();
      if (m.isTable()) {
        SnmpTable t = tables.get(m.table());
        if (t == null) {
          continue;
        }
        for (SnmpTable.Row row : t.rows()) {
          SeriesValue v = tableValue(m, row, lookups, state);
          if (v != null) {
            add(out, v, seriesSeen, duplicates);
          }
        }
        if (out.size() == before && t.size() == 0) {
          missing.add(m.name());
        }
      } else {
        SnmpValue raw = scalarValues.get(m.scalar());
        if (raw == null || raw.isException()) {
          missing.add(m.name());
          continue;
        }
        Map<String, String> labels = new TreeMap<>();
        for (Map.Entry<String, LabelDef> l : m.labels().entrySet()) {
          String value = l.getValue().value();
          if (value != null) {
            labels.put(l.getKey(), value);
          }
        }
        SeriesValue v = compute(m, raw, labels, m.name() + "|" + labels, null, state);
        if (v != null) {
          add(out, v, seriesSeen, duplicates);
        }
      }
    }
    return new Output(out, new ArrayList<>(missing), duplicates, truncated, budget);
  }

  /** The metadata of a profile (vendor, model, os_name, os_version, serial). */
  public static Map<String, String> metadata(ResolvedProfile profile, SnmpSession session)
      throws SnmpException {
    Map<String, String> out = new TreeMap<>();
    List<Oid> oids = profile.metadataOids();
    Map<Oid, SnmpValue> values = new HashMap<>();
    if (!oids.isEmpty()) {
      for (VarBind vb : session.get(oids)) {
        values.put(vb.oid(), vb.value());
      }
    }
    for (Map.Entry<String, MetadataDef> e : profile.metadata().entrySet()) {
      MetadataDef d = e.getValue();
      String text;
      if (d.value() != null) {
        text = d.value();
      } else {
        SnmpValue v = values.get(d.oid());
        text = v == null || v.isException() ? null : rawText(v);
      }
      text = refine(text, d.extract(), d.map());
      if (text != null && !text.isBlank()) {
        out.put(e.getKey(), cut(text.strip(), 128));
      }
    }
    return out;
  }

  // --- one row ---

  private static @Nullable SeriesValue tableValue(
      MetricDef m, SnmpTable.Row row, Map<Oid, SnmpTable> lookups, State state) {
    Oid index = row.index();
    if (m.filter() != null && !m.filter().test(text(row.get(m.filter().column())))) {
      return null;
    }
    SnmpValue raw = m.column() == null ? null : row.get(m.column());
    if (m.transform() != MetricDef.Transform.PERCENT_OF
        && m.transform() != MetricDef.Transform.DIFFERENCE
        && (raw == null || raw.isException())) {
      return null;
    }
    Map<String, String> labels = new TreeMap<>();
    for (Map.Entry<String, LabelDef> l : m.labels().entrySet()) {
      String v = label(l.getValue(), index, row, lookups);
      labels.put(l.getKey(), v == null || v.isEmpty() ? index.toString() : v);
    }
    String key = m.name() + "|" + m.origin() + "|" + index + "|" + labels;
    return compute(m, raw, labels, key, row, state);
  }

  private static @Nullable SeriesValue compute(
      MetricDef m,
      @Nullable SnmpValue raw,
      Map<String, String> labels,
      String key,
      SnmpTable.@Nullable Row row,
      State state) {
    String rawText = raw == null ? null : text(raw);
    if (!m.statusMap().isEmpty()) {
      String status = rawText == null ? null : m.statusMap().get(rawText);
      if (status == null) {
        return null;
      }
      if ("absent".equals(status)) {
        if (!state.present.contains(key)) {
          return null;
        }
        // A part that was there is gone: warning (docs/24 section 6.1).
        return new SeriesValue(m.name(), labels, MetricKind.GAUGE, m.unit(), 1);
      }
      state.present.add(key);
      return new SeriesValue(m.name(), labels, MetricKind.GAUGE, m.unit(), STATUS.get(status));
    }
    if (!m.valueMap().isEmpty()) {
      Double mapped = rawText == null ? null : m.valueMap().get(rawText);
      if (mapped == null) {
        mapped = m.valueMap().get("default");
      }
      if (mapped == null) {
        return null;
      }
      return new SeriesValue(m.name(), labels, m.kind(), m.unit(), mapped);
    }
    MetricDef.Transform t = m.transform();
    if (t == MetricDef.Transform.CHANGE_COUNT) {
      if (rawText == null) {
        return null;
      }
      String previous = state.lastText.put(key, rawText);
      if (previous == null) {
        return null;
      }
      return new SeriesValue(
          m.name(), labels, MetricKind.COUNTER, m.unit(), previous.equals(rawText) ? 0 : 1);
    }
    if (t == MetricDef.Transform.DOWN_AFTER_UP) {
      MetricDef.DownAfterUp d = m.downAfterUp();
      if (rawText == null || d == null) {
        return null;
      }
      if (d.up().contains(rawText)) {
        state.everUp.add(key);
        return new SeriesValue(m.name(), labels, MetricKind.GAUGE, m.unit(), 0);
      }
      boolean admin =
          d.admin() == null || (row != null && d.admin().test(text(row.get(d.admin().column()))));
      return new SeriesValue(
          m.name(),
          labels,
          MetricKind.GAUGE,
          m.unit(),
          admin && state.everUp.contains(key) ? 1 : 0);
    }
    if (t == MetricDef.Transform.PERCENT_OF) {
      MetricDef.PercentOf p = m.percentOf();
      if (p == null || row == null) {
        return null;
      }
      double total = p.total() == null ? Double.NaN : number(row.get(p.total()));
      double used = p.used() == null ? Double.NaN : number(row.get(p.used()));
      double free = p.free() == null ? Double.NaN : number(row.get(p.free()));
      double pct;
      if (p.total() == null) {
        pct = used + free > 0 ? used / (used + free) * 100.0 : Double.NaN;
      } else if (p.used() != null) {
        pct = total > 0 ? used / total * 100.0 : Double.NaN;
      } else {
        pct = total > 0 ? (total - free) / total * 100.0 : Double.NaN;
      }
      return finite(m, labels, pct);
    }
    if (t == MetricDef.Transform.DIFFERENCE) {
      MetricDef.Difference d = m.difference();
      if (d == null || row == null) {
        return null;
      }
      double a = number(row.get(d.minuend()));
      double b = number(row.get(d.subtrahend()));
      return finite(m, labels, (a - b) * m.scale() + m.offset());
    }
    if (m.kind() == MetricKind.COUNTER) {
      return counter(m, raw, labels, key, row, state);
    }
    double value = number(raw);
    if (Double.isNaN(value)) {
      return null;
    }
    if (t == MetricDef.Transform.ENTITY_SENSOR && row != null && m.table() != null) {
      Integer power = SENSOR_SCALE.get((int) number(row.get(m.table().append(1, 2))));
      double precision = number(row.get(m.table().append(1, 3)));
      if (power != null) {
        value = value * Math.pow(10, power);
      }
      if (!Double.isNaN(precision) && precision != 0) {
        value = value / Math.pow(10, precision);
      }
    }
    if (m.scaleColumn() != null && row != null) {
      value = value * number(row.get(m.scaleColumn()));
    }
    return finite(m, labels, value * m.scale() + m.offset());
  }

  /**
   * A counter's increase since the previous poll (docs/24 section 6.1): Counter64 and Counter32 by
   * their bits (a decrease is a reset: the interval is skipped), other numbers by their value.
   */
  private static @Nullable SeriesValue counter(
      MetricDef m,
      @Nullable SnmpValue raw,
      Map<String, String> labels,
      String key,
      SnmpTable.@Nullable Row row,
      State state) {
    if (raw == null) {
      return null;
    }
    double current;
    long bits = 0;
    boolean integer = raw.isNumeric();
    if (integer) {
      bits = raw.longValue();
      current = raw.doubleValue();
    } else {
      current = number(raw);
      if (Double.isNaN(current)) {
        return null;
      }
    }
    CounterBase prev = state.counters.put(key, new CounterBase(current, bits, integer));
    if (prev == null || prev.integer() != integer) {
      return null;
    }
    double delta;
    if (integer && raw.type() == SnmpValue.Type.COUNTER64) {
      long d = CounterMath.delta64(prev.bits(), bits);
      delta = d < 0 ? -1 : d;
    } else if (integer) {
      delta = bits >= prev.bits() ? bits - prev.bits() : -1;
    } else {
      delta = current - prev.value();
    }
    if (delta < 0) {
      return null;
    }
    double factor = 1;
    if (m.scaleColumn() != null && row != null) {
      factor = number(row.get(m.scaleColumn()));
    }
    return finite(m, labels, delta * m.scale() * factor);
  }

  private static @Nullable SeriesValue finite(MetricDef m, Map<String, String> labels, double v) {
    if (Double.isNaN(v) || Double.isInfinite(v)) {
      return null;
    }
    return new SeriesValue(m.name(), labels, m.kind(), m.unit(), v);
  }

  private static void add(
      List<SeriesValue> out, SeriesValue v, Set<String> seen, List<String> duplicates) {
    String key = v.name() + v.labels();
    if (!seen.add(key)) {
      if (duplicates.size() < 50) {
        duplicates.add(key);
      }
      return;
    }
    if (v.labels().size() > MetricTags.MAX_LABELS) {
      return;
    }
    out.add(v);
  }

  // --- labels ---

  private static @Nullable String label(
      LabelDef l, Oid index, SnmpTable.Row row, Map<Oid, SnmpTable> lookups) {
    String text;
    if (l.value() != null) {
      text = l.value();
    } else if (l.index()) {
      text = index.toString();
    } else if (l.indexPart() > 0) {
      text = l.indexPart() <= index.size() ? Long.toString(index.get(l.indexPart() - 1)) : null;
    } else if (l.column() != null) {
      text = text(row.get(l.column()));
    } else if (l.lookupColumn() != null) {
      SnmpTable lt = lookups.get(l.lookupColumn());
      Oid lookupIndex = index;
      if (l.lookupIndexFrom() != null) {
        String from = text(row.get(l.lookupIndexFrom()));
        lookupIndex = from == null || !Oid.isValid(from) ? null : Oid.parse(from);
      }
      text =
          lt == null || lookupIndex == null ? null : text(lt.value(lookupIndex, l.lookupColumn()));
    } else {
      text = null;
    }
    text = refine(text, l.extract(), l.map());
    return text == null ? null : cut(text, MetricTags.MAX_VALUE_LENGTH);
  }

  private static @Nullable String refine(
      @Nullable String text, @Nullable Pattern extract, Map<String, String> map) {
    String t = text;
    if (t != null && extract != null) {
      String input = t.length() > MAX_EXTRACT_INPUT ? t.substring(0, MAX_EXTRACT_INPUT) : t;
      Matcher mt = extract.matcher(input);
      t = mt.find() && mt.groupCount() >= 1 ? mt.group(1) : null;
    }
    if (t != null && !map.isEmpty()) {
      String mapped = map.get(t);
      if (mapped != null) {
        t = mapped;
      }
    }
    return t;
  }

  // --- raw values ---

  /** The trimmed raw text of a value (number, dotted OID, UTF-8 text), or null. */
  static @Nullable String text(@Nullable SnmpValue v) {
    if (v == null || v.isException()) {
      return null;
    }
    String t = rawText(v);
    return t == null ? null : t.strip();
  }

  private static @Nullable String rawText(SnmpValue v) {
    String t = v.text();
    if (t == null && v.type() == SnmpValue.Type.OCTET_STRING) {
      return v.hex();
    }
    return t;
  }

  /** The number of a value (an OCTET STRING with a decimal text counts, R2), or NaN. */
  static double number(@Nullable SnmpValue v) {
    if (v == null || v.isException()) {
      return Double.NaN;
    }
    if (v.isNumeric()) {
      return v.doubleValue();
    }
    if (v.type() == SnmpValue.Type.OCTET_STRING) {
      String t = v.text();
      if (t != null) {
        String s = t.strip();
        if (s.length() <= 40 && DECIMAL.matcher(s).matches()) {
          return new BigDecimal(s).doubleValue();
        }
      }
    }
    return Double.NaN;
  }

  private static int cells(SnmpTable t) {
    int n = 0;
    for (SnmpTable.Row r : t.rows()) {
      n += r.cells().size();
    }
    return n;
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }
}
