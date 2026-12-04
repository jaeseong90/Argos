/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import io.argos.agent.core.log.AgentLogger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * The application's Micrometer meters as {@code app_} metric series (F-A16, ADR-0010 C-279 A (4)):
 * the micrometer module registers every {@code MeterRegistry} at the exit of its constructor
 * ({@code Tracer.registerMeterRegistry}) and the metric collector reads the meters once per
 * collection on {@code argos-metrics} ({@link #collect}), never in advice and never on an
 * application thread.
 *
 * <p><b>Series</b> (names are snake case: the meter name lower-cased, every character outside
 * {@code [a-z0-9_]} replaced by {@code _}, the base unit of the meter appended when it is a plain
 * word the name does not already end with):
 *
 * <ul>
 *   <li>{@code Counter}, {@code FunctionCounter}: counter {@code app_<name>_total};
 *   <li>{@code Gauge}: gauge {@code app_<name>}; {@code TimeGauge}: gauge {@code
 *       app_<name>_seconds};
 *   <li>{@code Timer}: counters {@code app_<name>_seconds_count} and {@code
 *       app_<name>_seconds_sum}, gauge {@code app_<name>_seconds_max}; {@code FunctionTimer}: the
 *       count and the sum;
 *   <li>{@code DistributionSummary}: counters {@code app_<name>_count} and {@code app_<name>_sum},
 *       gauge {@code app_<name>_max}.
 * </ul>
 *
 * Tags become labels (keys in the same snake case, values cut at {@value #MAX_TAG_VALUE_CHARS}
 * characters). A tag whose key names personal data is dropped ({@link #deniedTagKey}: keys
 * containing {@code user}, {@code email}, {@code session}, {@code token}, {@code password}, {@code
 * secret}, {@code cookie} or {@code phone}, or with a word {@code ip}). Meters of the families the
 * agent collects itself are skipped ({@link #SKIPPED_PREFIXES}), as are long task timers and other
 * meter types, no-op meters and the step meters of push registries (their values are per export
 * step, not cumulative).
 *
 * <p><b>Registries</b>: composite registries are not registered (their meters delegate to the
 * registries they hold, which register themselves); a series that two registries both have is sent
 * once (the first registered registry wins). At most {@value #MAX_REGISTRIES} registries (further
 * ones counted in {@value #OVERFLOW_COUNTER}), weak references only.
 *
 * <p><b>Bounds</b>: at most {@code maxSeries} series ({@code metrics.micrometer.max-series},
 * default 200, inside {@code metrics.max-series}). A series keeps its place while it is sent; a new
 * series beyond the bound is dropped and counted in {@value #OVERFLOW_COUNTER} once per collection,
 * and a series not sent for {@value #EXPIRE_AFTER} collections gives its place back. At most
 * {@value #MAX_METERS_PER_REGISTRY} meters of a registry are read per collection.
 *
 * <p><b>No class loader pinned</b> (F-A36): the method handles on Micrometer's public interfaces
 * hang on the meter, id and tag classes themselves ({@link ClassValue}), as in {@link
 * PoolRegistry}; a registry entry holds a weak reference only. A method that throws or is missing
 * makes the value missing and counts in {@value #GETTER_ERRORS_COUNTER} (one WARN). Gauge functions
 * run on the metrics thread, as they do on the scrape thread of a Prometheus registry.
 *
 * <p>Thread-safe registration (application threads); {@link #collect} runs on the metrics thread
 * only.
 */
public final class MicrometerRegistry {
  /** Upper bound of registered registries. */
  public static final int MAX_REGISTRIES = 16;

  /** Meters of one registry read per collection at most. */
  public static final int MAX_METERS_PER_REGISTRY = 5_000;

  /** Characters of a tag value at most (ADR-0010 C-279 A (4)). */
  public static final int MAX_TAG_VALUE_CHARS = 64;

  /** Characters of a series base name at most (before the labels). */
  static final int MAX_BASE_CHARS = 128;

  /** Collections without a sample after which a series gives its place back. */
  static final int EXPIRE_AFTER = 120;

  /** Prefix of every series of this registry. */
  public static final String PREFIX = "app_";

  /** Registries not registered and series not sent because of the bounds. */
  public static final String OVERFLOW_COUNTER =
      "argos_agent_registry_overflow_total{registry=\"micrometer\"}";

  /** Micrometer methods that failed and expected methods a class lacks. */
  public static final String GETTER_ERRORS_COUNTER =
      "argos_agent_registry_getter_errors_total{registry=\"micrometer\"}";

  /**
   * Meter name prefixes the agent measures itself, so their Micrometer copies would only take
   * series: JVM, process, system, Tomcat, connection pools, HTTP server requests and disk; the
   * client libraries whose calls the agent records as steps and statistics (Kafka, Redis through
   * Lettuce, Spring Data Redis or Jedis, RabbitMQ, the MongoDB driver); executor meters; the log
   * event counters of Logback and Log4j 2 (the logs feature counts errors). ADR-0010 C-279 A (4),
   * C-279 (9).
   */
  static final String[] SKIPPED_PREFIXES = {
    "jvm.",
    "process.",
    "system.",
    "tomcat.",
    "hikaricp.",
    "jdbc.",
    "http.server.",
    "disk.",
    "kafka.",
    "spring.kafka.",
    "lettuce.",
    "spring.data.redis.",
    "jedis.",
    "rabbitmq.",
    "mongodb.driver.",
    "executor.",
    "logback.",
    "log4j2."
  };

  /** Substrings of a tag key (lower case) that make it personal data. */
  static final String[] DENIED_KEY_PARTS = {
    "user", "email", "session", "token", "password", "secret", "cookie", "phone"
  };

  /** Whole words of a tag key (lower case) that make it personal data. */
  static final String[] DENIED_KEY_WORDS = {"ip", "ipaddr", "ipaddress"};

  static final String METER_REGISTRY = "io.micrometer.core.instrument.MeterRegistry";
  static final String COMPOSITE_REGISTRY =
      "io.micrometer.core.instrument.composite.CompositeMeterRegistry";
  static final String METER = "io.micrometer.core.instrument.Meter";
  static final String METER_ID = "io.micrometer.core.instrument.Meter$Id";
  static final String TAG = "io.micrometer.core.instrument.Tag";
  static final String COUNTER = "io.micrometer.core.instrument.Counter";
  static final String FUNCTION_COUNTER = "io.micrometer.core.instrument.FunctionCounter";
  static final String GAUGE = "io.micrometer.core.instrument.Gauge";
  static final String TIME_GAUGE = "io.micrometer.core.instrument.TimeGauge";
  static final String TIMER = "io.micrometer.core.instrument.Timer";
  static final String FUNCTION_TIMER = "io.micrometer.core.instrument.FunctionTimer";
  static final String SUMMARY = "io.micrometer.core.instrument.DistributionSummary";
  static final String STEP_PACKAGE = "io.micrometer.core.instrument.step.";
  static final String NOOP_PACKAGE = "io.micrometer.core.instrument.noop.";

  /** Upper bound of the hierarchy walk (deep subclass or interface chains). */
  static final int MAX_DEPTH = 16;

  private static final ClassValue<RegistryAdapter> REGISTRIES =
      new ClassValue<RegistryAdapter>() {
        @Override
        protected RegistryAdapter computeValue(Class<?> type) {
          return RegistryAdapter.build(type);
        }
      };

  private static final ClassValue<MeterAdapter> METERS =
      new ClassValue<MeterAdapter>() {
        @Override
        protected MeterAdapter computeValue(Class<?> type) {
          return MeterAdapter.build(type);
        }
      };

  private static final ClassValue<IdAdapter> IDS =
      new ClassValue<IdAdapter>() {
        @Override
        protected IdAdapter computeValue(Class<?> type) {
          return IdAdapter.build(type);
        }
      };

  private static final ClassValue<TagAdapter> TAGS =
      new ClassValue<TagAdapter>() {
        @Override
        protected TagAdapter computeValue(Class<?> type) {
          return TagAdapter.build(type);
        }
      };

  private final AtomicReferenceArray<WeakReference<Object>> slots =
      new AtomicReferenceArray<WeakReference<Object>>(MAX_REGISTRIES);
  private final LongAdder overflow = new LongAdder();
  private final LongAdder getterErrors = new LongAdder();
  private final AtomicLong registered = new AtomicLong();

  // Metrics thread only.
  private final Map<String, Long> admitted = new LinkedHashMap<String, Long>();
  private long cycle;

  /**
   * Registers {@code registry}: true when it was added; false for null, a composite or unknown
   * object, a registry already registered or a full registry list (counted). Never throws.
   */
  public boolean register(Object registry) {
    if (registry == null) {
      return false;
    }
    try {
      Class<?> type = registry.getClass();
      if (hasAncestor(type, COMPOSITE_REGISTRY) || !hasAncestor(type, METER_REGISTRY)) {
        return false;
      }
      int free = -1;
      for (int i = 0; i < MAX_REGISTRIES; i++) {
        WeakReference<Object> ref = slots.get(i);
        Object live = ref == null ? null : ref.get();
        if (Getters.same(live, registry)) {
          return false;
        }
        if (live == null && free < 0) {
          free = i;
        }
      }
      WeakReference<Object> entry = new WeakReference<Object>(registry);
      for (int i = Math.max(free, 0); i < MAX_REGISTRIES; i++) {
        WeakReference<Object> old = slots.get(i);
        if ((old == null || old.get() == null) && slots.compareAndSet(i, old, entry)) {
          registered.incrementAndGet();
          return true;
        }
      }
      overflow.increment();
      AgentLogger.warnOnce(
          "registry.micrometer.overflow",
          "more than {} Micrometer registries: further registries are not read (counted in {})",
          MAX_REGISTRIES,
          OVERFLOW_COUNTER);
      return false;
    } catch (Throwable t) {
      getterErrors.increment();
      return false;
    }
  }

  /** Registries registered and still alive. */
  public int size() {
    int size = 0;
    for (int i = 0; i < MAX_REGISTRIES; i++) {
      WeakReference<Object> ref = slots.get(i);
      if (ref != null && ref.get() != null) {
        size++;
      }
    }
    return size;
  }

  /** Registries registered since the start (diagnostics). */
  public long registeredTotal() {
    return registered.get();
  }

  /**
   * Records the series of every registered registry into {@code out}, at most {@code maxSeries} of
   * them (0: none). Metrics thread only; never throws.
   */
  public void collect(MetricRegistry out, int maxSeries) {
    cycle++;
    if (maxSeries <= 0) {
      expire();
      return;
    }
    Set<String> sent = new HashSet<String>();
    boolean overflowed = false;
    for (int i = 0; i < MAX_REGISTRIES; i++) {
      WeakReference<Object> ref = slots.get(i);
      Object registry = ref == null ? null : ref.get();
      if (registry == null) {
        if (ref != null) {
          slots.compareAndSet(i, ref, null);
        }
        continue;
      }
      try {
        overflowed |= collect(registry, out, maxSeries, sent);
      } catch (Throwable t) {
        failed(registry, t);
      }
    }
    if (overflowed) {
      overflow.increment();
      AgentLogger.warnOnce(
          "registry.micrometer.series",
          "more than {} Micrometer series: further series are not sent (counted in {};"
              + " metrics.micrometer.max-series)",
          maxSeries,
          OVERFLOW_COUNTER);
    }
    expire();
  }

  /** The registry's counters by OpenMetrics name. */
  public Map<String, Long> counters() {
    Map<String, Long> out = new LinkedHashMap<String, Long>();
    out.put(OVERFLOW_COUNTER, overflow.sum());
    out.put(GETTER_ERRORS_COUNTER, getterErrors.sum());
    return Collections.unmodifiableMap(out);
  }

  /** {@value #OVERFLOW_COUNTER}. */
  public long overflowTotal() {
    return overflow.sum();
  }

  /** {@value #GETTER_ERRORS_COUNTER}. */
  public long getterErrorsTotal() {
    return getterErrors.sum();
  }

  /** Series admitted now (tests). */
  int admittedSeries() {
    return admitted.size();
  }

  // --- reading ---------------------------------------------------------------------------------

  /** One registry; true when a series was refused by the bound. */
  private boolean collect(Object registry, MetricRegistry out, int maxSeries, Set<String> sent)
      throws Throwable {
    RegistryAdapter ra = REGISTRIES.get(registry.getClass());
    if (ra.getMeters == null) {
      return false;
    }
    Object meters = ra.getMeters.invokeExact(registry);
    if (!(meters instanceof Iterable)) {
      return false;
    }
    boolean overflowed = false;
    int read = 0;
    for (Object meter : (Iterable<?>) meters) {
      if (meter == null) {
        continue;
      }
      if (++read > MAX_METERS_PER_REGISTRY) {
        break;
      }
      try {
        overflowed |= meter(meter, out, maxSeries, sent);
      } catch (Throwable t) {
        failed(meter, t);
      }
    }
    return overflowed;
  }

  private boolean meter(Object meter, MetricRegistry out, int maxSeries, Set<String> sent)
      throws Throwable {
    Class<?> type = meter.getClass();
    String className = type.getName();
    if (className.startsWith(NOOP_PACKAGE)) {
      return false;
    }
    MeterAdapter ma = METERS.get(type);
    if (ma.kind == MeterAdapter.NONE || ma.getId == null) {
      return false;
    }
    if (ma.cumulativeOnly() && className.startsWith(STEP_PACKAGE)) {
      return false;
    }
    Object id = ma.getId.invokeExact(meter);
    if (id == null) {
      return false;
    }
    IdAdapter ia = IDS.get(id.getClass());
    if (ia.getName == null) {
      return false;
    }
    Object rawName = ia.getName.invokeExact(id);
    if (!(rawName instanceof String) || skipped((String) rawName)) {
      return false;
    }
    String baseUnit = null;
    if (ia.getBaseUnit != null) {
      Object unit = ia.getBaseUnit.invokeExact(id);
      baseUnit = unit instanceof String ? (String) unit : null;
    }
    String[] labels = labels(ia, id);
    String stem = PREFIX + snake((String) rawName, MAX_BASE_CHARS);
    boolean overflowed = false;
    switch (ma.kind) {
      case MeterAdapter.COUNTER:
        overflowed |=
            series(
                out,
                maxSeries,
                sent,
                true,
                suffix(withUnit(stem, baseUnit), "_total"),
                labels,
                number(ma.first, meter));
        break;
      case MeterAdapter.GAUGE:
        overflowed |=
            series(
                out,
                maxSeries,
                sent,
                false,
                withUnit(stem, baseUnit),
                labels,
                number(ma.first, meter));
        break;
      case MeterAdapter.TIME_GAUGE:
        overflowed |=
            series(
                out,
                maxSeries,
                sent,
                false,
                withUnit(stem, "seconds"),
                labels,
                number(ma.first, meter));
        break;
      case MeterAdapter.TIMER:
        {
          String base = withUnit(stem, "seconds");
          overflowed |=
              series(out, maxSeries, sent, true, base + "_count", labels, number(ma.first, meter));
          overflowed |=
              series(out, maxSeries, sent, true, base + "_sum", labels, number(ma.second, meter));
          if (ma.third != null) {
            overflowed |=
                series(out, maxSeries, sent, false, base + "_max", labels, number(ma.third, meter));
          }
          break;
        }
      case MeterAdapter.SUMMARY:
        {
          String base = withUnit(stem, baseUnit);
          overflowed |=
              series(out, maxSeries, sent, true, base + "_count", labels, number(ma.first, meter));
          overflowed |=
              series(out, maxSeries, sent, true, base + "_sum", labels, number(ma.second, meter));
          overflowed |=
              series(out, maxSeries, sent, false, base + "_max", labels, number(ma.third, meter));
          break;
        }
      default:
        break;
    }
    return overflowed;
  }

  /**
   * Records one series when it is admitted; true when it was refused by {@code maxSeries}. A
   * missing value (NaN, a failed method) records nothing.
   */
  private boolean series(
      MetricRegistry out,
      int maxSeries,
      Set<String> sent,
      boolean counter,
      String base,
      String[] labels,
      double value) {
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      return false;
    }
    String name = MetricRegistry.name(base, labels);
    if (!sent.add(name)) {
      return false;
    }
    Long seen = admitted.get(name);
    if (seen == null) {
      if (admitted.size() >= maxSeries) {
        return true;
      }
    }
    admitted.put(name, Long.valueOf(cycle));
    if (counter) {
      out.counter(name, value);
    } else {
      out.gauge(name, value);
    }
    return false;
  }

  private void expire() {
    Iterator<Map.Entry<String, Long>> it = admitted.entrySet().iterator();
    while (it.hasNext()) {
      if (cycle - it.next().getValue().longValue() >= EXPIRE_AFTER) {
        it.remove();
      }
    }
  }

  /** The tag pairs of {@code id} as label pairs, denied keys left out. */
  private String[] labels(IdAdapter ia, Object id) throws Throwable {
    if (ia.getTags == null) {
      return new String[0];
    }
    Object tags = ia.getTags.invokeExact(id);
    if (!(tags instanceof Iterable)) {
      return new String[0];
    }
    List<String> pairs = new ArrayList<String>();
    int count = 0;
    for (Object tag : (Iterable<?>) tags) {
      if (tag == null || ++count > 32) {
        continue;
      }
      TagAdapter ta = TAGS.get(tag.getClass());
      if (ta.getKey == null || ta.getValue == null) {
        continue;
      }
      Object key = ta.getKey.invokeExact(tag);
      Object value = ta.getValue.invokeExact(tag);
      if (!(key instanceof String) || !(value instanceof String) || deniedTagKey((String) key)) {
        continue;
      }
      String label = snake((String) key, 64);
      if (label.isEmpty()) {
        continue;
      }
      String v = (String) value;
      pairs.add(label);
      pairs.add(v.length() > MAX_TAG_VALUE_CHARS ? cutChars(v, MAX_TAG_VALUE_CHARS) : v);
    }
    return pairs.toArray(new String[0]);
  }

  /** A double value of an adapted getter; NaN when there is none or it failed (counted). */
  private double number(MethodHandle getter, Object meter) {
    if (getter == null) {
      return Double.NaN;
    }
    try {
      Object value = getter.invokeExact(meter);
      return value instanceof Number ? ((Number) value).doubleValue() : Double.NaN;
    } catch (Throwable t) {
      failed(meter, t);
      return Double.NaN;
    }
  }

  private void failed(Object target, Throwable t) {
    getterErrors.increment();
    AgentLogger.warnOnce(
        "registry.micrometer.getter",
        "a Micrometer method of {} failed with {}: the value is reported missing (counted in {})",
        target.getClass(),
        t.getClass(),
        GETTER_ERRORS_COUNTER);
  }

  // --- names -----------------------------------------------------------------------------------

  /** True for a meter name of a family the agent collects itself. */
  static boolean skipped(String meterName) {
    for (String prefix : SKIPPED_PREFIXES) {
      if (meterName.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  /** True for a tag key that names personal data (see the class comment). */
  static boolean deniedTagKey(String key) {
    String lower = key.toLowerCase(Locale.ROOT);
    for (String part : DENIED_KEY_PARTS) {
      if (lower.contains(part)) {
        return true;
      }
    }
    // Words: split at every non-alphanumeric character and at lower-to-upper case changes.
    StringBuilder word = new StringBuilder();
    for (int i = 0; i <= key.length(); i++) {
      char c = i < key.length() ? key.charAt(i) : '.';
      boolean boundary =
          !Character.isLetterOrDigit(c)
              || (i > 0 && Character.isUpperCase(c) && Character.isLowerCase(key.charAt(i - 1)));
      if (boundary && word.length() > 0) {
        String w = word.toString().toLowerCase(Locale.ROOT);
        for (String denied : DENIED_KEY_WORDS) {
          if (w.equals(denied)) {
            return true;
          }
        }
        word.setLength(0);
      }
      if (Character.isLetterOrDigit(c)) {
        word.append(c);
      }
    }
    return false;
  }

  /**
   * {@code text} in snake case: lower case, every character outside {@code [a-z0-9_]} replaced by
   * {@code _}, runs of {@code _} folded, no leading or trailing {@code _}, at most {@code max}
   * characters; a leading digit gets a {@code _} in front.
   */
  static String snake(String text, int max) {
    StringBuilder out = new StringBuilder(Math.min(text.length(), max) + 1);
    boolean underscore = false;
    for (int i = 0; i < text.length() && out.length() < max; i++) {
      char c = Character.toLowerCase(text.charAt(i));
      boolean keep = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
      if (keep) {
        if (out.length() == 0 && c >= '0' && c <= '9') {
          out.append('_');
        }
        out.append(c);
        underscore = false;
      } else if (!underscore && out.length() > 0) {
        out.append('_');
        underscore = true;
      }
    }
    int end = out.length();
    while (end > 0 && out.charAt(end - 1) == '_') {
      end--;
    }
    out.setLength(end);
    return out.toString();
  }

  /** {@code base} followed by {@code _<unit>} unless it ends with it or the unit is not a word. */
  static String withUnit(String base, String unit) {
    if (unit == null || unit.isEmpty() || unit.length() > 16) {
      return base;
    }
    for (int i = 0; i < unit.length(); i++) {
      char c = unit.charAt(i);
      if (c < 'a' || c > 'z') {
        return base;
      }
    }
    return base.endsWith("_" + unit) ? base : base + "_" + unit;
  }

  /** {@code base} followed by {@code suffix} unless it ends with it already. */
  static String suffix(String base, String suffix) {
    return base.endsWith(suffix) ? base : base + suffix;
  }

  /** At most {@code max} characters of {@code text}, never splitting a surrogate pair. */
  static String cutChars(String text, int max) {
    int end = max;
    if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end);
  }

  // --- hierarchy -------------------------------------------------------------------------------

  /** True when {@code type} or a superclass is named {@code name}. */
  static boolean hasAncestor(Class<?> type, String name) {
    Class<?> c = type;
    for (int depth = 0; c != null && depth < MAX_DEPTH; depth++) {
      if (c.getName().equals(name)) {
        return true;
      }
      c = c.getSuperclass();
    }
    return false;
  }

  /**
   * The public type named {@code name} among {@code type}, its superclasses and the interfaces of
   * all of them (no class is loaded), or null.
   */
  static Class<?> find(Class<?> type, String name) {
    Class<?> c = type;
    for (int depth = 0; c != null && depth < MAX_DEPTH; depth++) {
      if (c.getName().equals(name)) {
        return Modifier.isPublic(c.getModifiers()) ? c : null;
      }
      Class<?> found = findInterface(c, name, 0);
      if (found != null) {
        return found;
      }
      c = c.getSuperclass();
    }
    return null;
  }

  private static Class<?> findInterface(Class<?> type, String name, int depth) {
    if (depth >= MAX_DEPTH) {
      return null;
    }
    for (Class<?> i : type.getInterfaces()) {
      if (i.getName().equals(name)) {
        return Modifier.isPublic(i.getModifiers()) ? i : null;
      }
      Class<?> found = findInterface(i, name, depth + 1);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /**
   * The public method {@code name} of the public type {@code owner} with {@code parameters},
   * adapted to {@code (Object)Object} with {@code arguments} bound after the receiver; null when
   * there is none or it is not accessible.
   */
  static MethodHandle getter(
      Class<?> owner, String name, Class<?>[] parameters, Object[] arguments) {
    if (owner == null || !Modifier.isPublic(owner.getModifiers())) {
      return null;
    }
    try {
      Method method = owner.getMethod(name, parameters);
      MethodHandle handle =
          MethodHandles.publicLookup()
              .in(owner)
              .findVirtual(owner, name, MethodType.methodType(method.getReturnType(), parameters));
      if (arguments.length > 0) {
        handle = MethodHandles.insertArguments(handle, 1, arguments);
      }
      return handle.asType(Getters.OBJECT_GETTER);
    } catch (NoSuchMethodException | IllegalAccessException | RuntimeException | LinkageError e) {
      return null;
    }
  }

  static MethodHandle getter(Class<?> owner, String name) {
    return getter(owner, name, new Class<?>[0], new Object[0]);
  }

  static MethodHandle seconds(Class<?> owner, String name) {
    return getter(owner, name, new Class<?>[] {TimeUnit.class}, new Object[] {TimeUnit.SECONDS});
  }

  // --- adapters (kept on the library classes, see the class comment) ---------------------------

  /** {@code MeterRegistry.getMeters()}. */
  static final class RegistryAdapter {
    final MethodHandle getMeters;

    private RegistryAdapter(MethodHandle getMeters) {
      this.getMeters = getMeters;
    }

    static RegistryAdapter build(Class<?> type) {
      Class<?> registry = find(type, METER_REGISTRY);
      return new RegistryAdapter(registry == null ? null : getter(registry, "getMeters"));
    }
  }

  /** The kind of a meter class and the handles of its values. */
  static final class MeterAdapter {
    static final int NONE = 0;
    static final int COUNTER = 1;
    static final int GAUGE = 2;
    static final int TIME_GAUGE = 3;
    static final int TIMER = 4;
    static final int SUMMARY = 5;

    final int kind;
    final MethodHandle getId;
    final MethodHandle first;
    final MethodHandle second;
    final MethodHandle third;

    private MeterAdapter(
        int kind, MethodHandle getId, MethodHandle first, MethodHandle second, MethodHandle third) {
      this.kind = kind;
      this.getId = getId;
      this.first = first;
      this.second = second;
      this.third = third;
    }

    /** Counters, timers and summaries: cumulative values only (not the step meters). */
    boolean cumulativeOnly() {
      return kind == COUNTER || kind == TIMER || kind == SUMMARY;
    }

    static MeterAdapter build(Class<?> type) {
      Class<?> meter = find(type, METER);
      MethodHandle getId = meter == null ? null : getter(meter, "getId");
      Class<?> c;
      // TimeGauge before Gauge, FunctionTimer and Timer, FunctionCounter and Counter: disjoint.
      if ((c = find(type, MicrometerRegistry.TIME_GAUGE)) != null) {
        return new MeterAdapter(TIME_GAUGE, getId, seconds(c, "value"), null, null);
      }
      if ((c = find(type, MicrometerRegistry.GAUGE)) != null) {
        return new MeterAdapter(GAUGE, getId, getter(c, "value"), null, null);
      }
      if ((c = find(type, MicrometerRegistry.COUNTER)) != null) {
        return new MeterAdapter(COUNTER, getId, getter(c, "count"), null, null);
      }
      if ((c = find(type, MicrometerRegistry.FUNCTION_COUNTER)) != null) {
        return new MeterAdapter(COUNTER, getId, getter(c, "count"), null, null);
      }
      if ((c = find(type, MicrometerRegistry.TIMER)) != null) {
        return new MeterAdapter(
            TIMER, getId, getter(c, "count"), seconds(c, "totalTime"), seconds(c, "max"));
      }
      if ((c = find(type, MicrometerRegistry.FUNCTION_TIMER)) != null) {
        return new MeterAdapter(TIMER, getId, getter(c, "count"), seconds(c, "totalTime"), null);
      }
      if ((c = find(type, MicrometerRegistry.SUMMARY)) != null) {
        return new MeterAdapter(
            SUMMARY, getId, getter(c, "count"), getter(c, "totalAmount"), getter(c, "max"));
      }
      return new MeterAdapter(NONE, getId, null, null, null);
    }
  }

  /** {@code Meter.Id}: name, tags, base unit. */
  static final class IdAdapter {
    final MethodHandle getName;
    final MethodHandle getTags;
    final MethodHandle getBaseUnit;

    private IdAdapter(MethodHandle getName, MethodHandle getTags, MethodHandle getBaseUnit) {
      this.getName = getName;
      this.getTags = getTags;
      this.getBaseUnit = getBaseUnit;
    }

    static IdAdapter build(Class<?> type) {
      Class<?> id = find(type, METER_ID);
      if (id == null) {
        return new IdAdapter(null, null, null);
      }
      return new IdAdapter(getter(id, "getName"), getter(id, "getTags"), getter(id, "getBaseUnit"));
    }
  }

  /** {@code Tag}: key and value. */
  static final class TagAdapter {
    final MethodHandle getKey;
    final MethodHandle getValue;

    private TagAdapter(MethodHandle getKey, MethodHandle getValue) {
      this.getKey = getKey;
      this.getValue = getValue;
    }

    static TagAdapter build(Class<?> type) {
      Class<?> tag = find(type, TAG);
      return tag == null
          ? new TagAdapter(null, null)
          : new TagAdapter(getter(tag, "getKey"), getter(tag, "getValue"));
    }
  }
}
