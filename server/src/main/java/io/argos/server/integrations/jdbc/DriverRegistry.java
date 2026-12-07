/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Driver;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The JDBC drivers of the integrations runner (ADR-0011 C-295 (4) with the PM update of 2026-12-07,
 * docs/21 section 5.3).
 *
 * <ul>
 *   <li>PostgreSQL (pgjdbc, BSD-2-Clause) and SQL Server (mssql-jdbc, MIT) ship with the server:
 *       the candidate {@value #SHIPPED} of their vendor, from the server's class path.
 *   <li>MySQL Connector/J (GPLv2 with the FOSS exception) and Oracle ojdbc (FUTC) are never
 *       shipped: the operator puts their jars into the driver directory ({@code
 *       argos.integrations.driver-dir}, default {@code /data/drivers}). The directory may hold
 *       several versions per vendor (ojdbc8 19.x for Oracle 11g and 12c next to ojdbc11 23.x for
 *       19c and later; Connector/J 8.0 for MySQL 5.6 and 5.7 next to 9.x for 8.0 and later), and
 *       older pgjdbc or mssql-jdbc jars (mssql-jdbc 10.2 or 11.2 for SQL Server 2012 and 2014) as
 *       overrides of the shipped ones.
 *   <li>Each jar is a candidate with the jar's file name as its id and gets its own {@link
 *       URLClassLoader} whose parent is the platform class loader, so a driver sees neither the
 *       server's classes nor another driver; an Oracle {@code orai18n.jar} joins the loaders of the
 *       Oracle drivers of its major version. The driver is called directly ({@link
 *       Driver#connect}), never through {@code DriverManager}.
 *   <li>A target selects a candidate explicitly, or automatically ({@link #autoOrder}): the newest
 *       candidate that supports the server version ({@link DriverSupport}), the newest of all while
 *       the version is not known.
 * </ul>
 *
 * <p>The directory is read at most every {@value #RESCAN_SECONDS} seconds (and on demand from the
 * drivers API). Only regular files ending in {@code .jar} directly in it count (no symbolic links,
 * no subdirectories), at most {@value #MAX_JARS} of at most 64 MiB. On POSIX a jar or directory
 * writable by group or others is not loaded ({@code driver_insecure}): anyone who can change it
 * could run code in the server. When a jar changes, a new class loader is made (the candidate's
 * generation grows, sessions reconnect) and the old one is closed ten minutes later. File names,
 * versions and SHA-256 digests are shown to administrators so they can compare them with the
 * vendor's published checksums.
 */
public final class DriverRegistry implements AutoCloseable {

  /** The id of a shipped driver. */
  public static final String SHIPPED = "shipped";

  /** Seconds between directory reads. */
  public static final int RESCAN_SECONDS = 30;

  /** Jars read at most. */
  public static final int MAX_JARS = 32;

  /** Largest jar read. */
  public static final long MAX_JAR_BYTES = 64L * 1024 * 1024;

  /** Time a replaced class loader stays open for the sessions that still use it. */
  static final Duration RETIRE_AFTER = Duration.ofMinutes(10);

  private static final Logger LOG = LoggerFactory.getLogger(DriverRegistry.class);

  private static final String PG_DRIVER = "org.postgresql.Driver";
  private static final String MSSQL_DRIVER = "com.microsoft.sqlserver.jdbc.SQLServerDriver";
  private static final String MYSQL_DRIVER = "com.mysql.cj.jdbc.Driver";
  private static final String ORACLE_DRIVER = "oracle.jdbc.OracleDriver";
  private static final String INSECURE = "insecure_permissions";
  private static final Pattern FILE_VERSION = Pattern.compile("-(\\d[0-9A-Za-z.\\-_]*)\\.jar$");

  /** The role of a jar in the directory. */
  public enum JarRole {
    /** A driver jar (a candidate). */
    DRIVER,
    /** A helper jar loaded with the drivers of its vendor (Oracle {@code orai18n.jar}). */
    HELPER,
    /** Not used (the note says why). */
    IGNORED
  }

  /**
   * One jar of the directory.
   *
   * @param file the file name (text only)
   * @param sizeBytes the size
   * @param sha256 the SHA-256 of the content (lower-case hex), or null when it was not read
   * @param version the version from the manifest or the file name, or null
   * @param vendor the vendor it belongs to, or null
   * @param role its role
   * @param note why it is ignored or not loaded, or null ({@code unsupported_driver}, {@code
   *     not_a_driver}, {@code too_large}, {@code unreadable}, {@code not_regular_file}, {@code
   *     insecure_permissions}, {@code limit_reached})
   */
  public record JarInfo(
      String file,
      long sizeBytes,
      @Nullable String sha256,
      @Nullable String version,
      @Nullable Vendor vendor,
      JarRole role,
      @Nullable String note) {}

  /**
   * One driver a target can use.
   *
   * @param id {@value #SHIPPED} or the jar's file name
   * @param vendor the vendor
   * @param source {@code shipped} or {@code directory}
   * @param driverClass the driver class name
   * @param version the driver version, or null
   * @param supportedServers the server versions it supports ({@link DriverSupport#describe}), or
   *     null when the driver line is not in the table
   * @param jar the driver jar (directory candidates), or null
   * @param helpers the helper jars loaded with it
   * @param reason null when usable, else {@code driver_insecure} or {@code driver_load_failed}
   * @param detail the failure class of a load failure, or null
   */
  public record Candidate(
      String id,
      Vendor vendor,
      String source,
      String driverClass,
      @Nullable String version,
      @Nullable String supportedServers,
      @Nullable JarInfo jar,
      List<JarInfo> helpers,
      @Nullable String reason,
      @Nullable String detail) {

    /** Copies the list. */
    public Candidate {
      helpers = List.copyOf(helpers);
    }

    /** Whether connections can use it. */
    public boolean usable() {
      return reason == null;
    }
  }

  /**
   * One read of the directory.
   *
   * @param directory the configured directory
   * @param directoryState {@code ok}, {@code missing}, {@code not_directory}, {@code unreadable} or
   *     {@code insecure_permissions}
   * @param candidates every candidate, by vendor, newest first
   * @param ignored the jars that are not used
   * @param scannedAt when it was read
   */
  public record Scan(
      String directory,
      String directoryState,
      List<Candidate> candidates,
      List<JarInfo> ignored,
      Instant scannedAt) {

    /** Copies the lists. */
    public Scan {
      candidates = List.copyOf(candidates);
      ignored = List.copyOf(ignored);
    }

    /** The candidates of a vendor, newest first. */
    public List<Candidate> of(Vendor vendor) {
      return candidates.stream().filter(c -> c.vendor() == vendor).toList();
    }
  }

  /**
   * A usable driver.
   *
   * @param vendor the vendor
   * @param candidateId the candidate id
   * @param driver the driver instance
   * @param version the driver version, or null
   * @param generation grows when the candidate's jars change (sessions of an older generation
   *     reconnect)
   */
  public record DriverHandle(
      Vendor vendor, String candidateId, Driver driver, @Nullable String version, long generation) {

    /** Whether this driver supports a server version. */
    public DriverSupport.Support support(@Nullable String serverVersion) {
      return DriverSupport.support(vendor, version, serverVersion);
    }
  }

  /** No usable driver for a vendor or a selection. */
  public static final class DriverUnavailableException extends Exception {
    private static final long serialVersionUID = 1L;

    private final String reason;
    private final @Nullable String detail;

    DriverUnavailableException(String reason, @Nullable String detail) {
      super(reason, null, false, false);
      this.reason = reason;
      this.detail = detail;
    }

    /** {@code driver_missing}, {@code driver_insecure} or {@code driver_load_failed}. */
    public String reason() {
      return reason;
    }

    /** What is missing or the failure class of a load failure, or null. */
    public @Nullable String detail() {
      return detail;
    }
  }

  private final Path directory;
  private final Clock clock;
  private final ClassLoader shippedLoader;
  private final Map<String, Loaded> loaded = new HashMap<>();
  private final List<Retired> retired = new ArrayList<>();
  private @Nullable Scan last;
  private long generation;

  /**
   * The registry of {@code directory}.
   *
   * @param shippedLoader the class loader of the shipped drivers (the server's)
   */
  public DriverRegistry(Path directory, Clock clock, ClassLoader shippedLoader) {
    this.directory = Objects.requireNonNull(directory, "directory");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.shippedLoader = Objects.requireNonNull(shippedLoader, "shippedLoader");
  }

  /** The configured directory. */
  public Path directory() {
    return directory;
  }

  /**
   * The drivers now: the last read when it is younger than {@value #RESCAN_SECONDS} seconds and
   * {@code force} is false, else a new read.
   */
  public synchronized Scan scan(boolean force) {
    Instant now = clock.instant();
    Scan s = last;
    if (!force && s != null && s.scannedAt().plusSeconds(RESCAN_SECONDS).isAfter(now)) {
      return s;
    }
    closeRetired(now);
    Scan fresh = read(now);
    last = fresh;
    return fresh;
  }

  /**
   * The driver of a target: the selected candidate, or the first of {@link #autoOrder}.
   *
   * @param selection {@value #SHIPPED}, a jar file name, or null for automatic selection
   * @param serverVersion the last known server version (major.minor), or null
   * @throws DriverUnavailableException when there is none
   */
  public synchronized DriverHandle select(
      Vendor vendor, @Nullable String selection, @Nullable String serverVersion)
      throws DriverUnavailableException {
    if (selection != null) {
      Candidate c =
          scan(false).of(vendor).stream()
              .filter(x -> x.id().equals(selection))
              .findFirst()
              .orElseThrow(
                  () ->
                      new DriverUnavailableException(
                          Reasons.DRIVER_MISSING, "selected driver not found: " + selection));
      return handle(c);
    }
    List<DriverHandle> order = autoOrder(vendor, serverVersion);
    if (order.isEmpty()) {
      List<Candidate> all = scan(false).of(vendor);
      if (all.isEmpty()) {
        throw new DriverUnavailableException(Reasons.DRIVER_MISSING, null);
      }
      Candidate first = all.get(0);
      throw new DriverUnavailableException(Objects.requireNonNull(first.reason()), first.detail());
    }
    return order.get(0);
  }

  /**
   * The usable drivers of a vendor in the order of automatic selection: by support of {@code
   * serverVersion} (supported, unverified, unknown, unsupported), then newest first, the shipped
   * driver first among equal versions.
   */
  public synchronized List<DriverHandle> autoOrder(Vendor vendor, @Nullable String serverVersion) {
    List<Candidate> usable =
        new ArrayList<>(scan(false).of(vendor).stream().filter(Candidate::usable).toList());
    usable.sort(
        Comparator.comparingInt(
                (Candidate c) -> DriverSupport.support(vendor, c.version(), serverVersion).rank())
            .thenComparing(Candidate::version, Comparator.nullsLast(DriverRegistry::newestFirst))
            .thenComparingInt(c -> SHIPPED.equals(c.id()) ? 0 : 1));
    List<DriverHandle> out = new ArrayList<>();
    for (Candidate c : usable) {
      Loaded l = loaded.get(key(vendor, c.id()));
      if (l != null) {
        out.add(new DriverHandle(vendor, c.id(), l.driver, c.version(), l.generation));
      }
    }
    return out;
  }

  @Override
  public synchronized void close() {
    for (Loaded l : loaded.values()) {
      closeQuietly(l.loader);
    }
    loaded.clear();
    for (Retired r : retired) {
      closeQuietly(r.loader);
    }
    retired.clear();
  }

  private DriverHandle handle(Candidate c) throws DriverUnavailableException {
    if (!c.usable()) {
      throw new DriverUnavailableException(Objects.requireNonNull(c.reason()), c.detail());
    }
    Loaded l = loaded.get(key(c.vendor(), c.id()));
    if (l == null) {
      throw new DriverUnavailableException(Reasons.DRIVER_LOAD_FAILED, null);
    }
    return new DriverHandle(c.vendor(), c.id(), l.driver, c.version(), l.generation);
  }

  private Scan read(Instant now) {
    String state = "ok";
    List<JarInfo> jars = new ArrayList<>();
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
      state = "missing";
    } else if (!Files.isDirectory(directory)) {
      state = "not_directory";
    } else if (!Files.isReadable(directory)) {
      state = "unreadable";
    } else {
      boolean insecureDir = writableByOthers(directory);
      if (insecureDir) {
        state = "insecure_permissions";
      }
      jars = listJars(insecureDir);
    }
    List<JarInfo> ignored = new ArrayList<>();
    List<Candidate> candidates = new ArrayList<>();
    Set<String> live = new HashSet<>();
    for (Vendor vendor : Vendor.values()) {
      List<Candidate> ofVendor = new ArrayList<>();
      if (vendor == Vendor.POSTGRESQL) {
        ofVendor.add(shipped(vendor, PG_DRIVER));
      } else if (vendor == Vendor.SQLSERVER) {
        ofVendor.add(shipped(vendor, MSSQL_DRIVER));
      }
      List<JarInfo> helpers = new ArrayList<>();
      for (JarInfo j : jars) {
        if (j.vendor() == vendor && j.role() == JarRole.HELPER && j.note() == null) {
          helpers.add(j);
        }
      }
      for (JarInfo j : jars) {
        if (j.vendor() != vendor || j.role() != JarRole.DRIVER) {
          continue;
        }
        if (INSECURE.equals(j.note())) {
          ofVendor.add(
              new Candidate(
                  j.file(),
                  vendor,
                  "directory",
                  driverClass(vendor),
                  j.version(),
                  DriverSupport.describe(vendor, j.version()),
                  j,
                  List.of(),
                  Reasons.DRIVER_INSECURE,
                  null));
        } else {
          ofVendor.add(fromDirectory(vendor, driverClass(vendor), j, helpersFor(j, helpers), now));
        }
      }
      ofVendor.sort(
          Comparator.comparing(
                  Candidate::version, Comparator.nullsLast(DriverRegistry::newestFirst))
              .thenComparingInt(c -> SHIPPED.equals(c.id()) ? 0 : 1)
              .thenComparing(Candidate::id));
      for (Candidate c : ofVendor) {
        live.add(key(vendor, c.id()));
      }
      candidates.addAll(ofVendor);
    }
    for (JarInfo j : jars) {
      if (j.role() == JarRole.IGNORED || (j.role() == JarRole.HELPER && j.note() != null)) {
        ignored.add(j);
      }
    }
    for (String k : new ArrayList<>(loaded.keySet())) {
      if (!live.contains(k)) {
        retire(k, now);
      }
    }
    ignored.sort(Comparator.comparing(JarInfo::file));
    return new Scan(directory.toString(), state, candidates, ignored, now);
  }

  private Candidate shipped(Vendor vendor, String className) {
    String k = key(vendor, SHIPPED);
    Loaded l = loaded.get(k);
    if (l == null) {
      try {
        Driver d =
            Class.forName(className, true, shippedLoader)
                .asSubclass(Driver.class)
                .getDeclaredConstructor()
                .newInstance();
        l = new Loaded(d, null, "", ++generation);
        loaded.put(k, l);
      } catch (ReflectiveOperationException | LinkageError | ClassCastException e) {
        return new Candidate(
            SHIPPED,
            vendor,
            "shipped",
            className,
            null,
            null,
            null,
            List.of(),
            Reasons.DRIVER_LOAD_FAILED,
            e.getClass().getSimpleName());
      }
    }
    String version = version(l.driver);
    return new Candidate(
        SHIPPED,
        vendor,
        "shipped",
        className,
        version,
        DriverSupport.describe(vendor, version),
        null,
        List.of(),
        null,
        null);
  }

  private Candidate fromDirectory(
      Vendor vendor, String className, JarInfo jar, List<JarInfo> helpers, Instant now) {
    List<JarInfo> used = new ArrayList<>();
    used.add(jar);
    used.addAll(helpers);
    String fingerprint = fingerprint(used);
    String k = key(vendor, jar.file());
    Loaded l = loaded.get(k);
    String supported = DriverSupport.describe(vendor, jar.version());
    if (l == null || !fingerprint.equals(l.fingerprint)) {
      retire(k, now);
      URLClassLoader loader;
      try {
        URL[] urls = new URL[used.size()];
        for (int i = 0; i < used.size(); i++) {
          urls[i] = directory.resolve(used.get(i).file()).toUri().toURL();
        }
        loader =
            new URLClassLoader(
                "argos-jdbc-" + vendor.key(), urls, ClassLoader.getPlatformClassLoader());
      } catch (MalformedURLException e) {
        return new Candidate(
            jar.file(),
            vendor,
            "directory",
            className,
            jar.version(),
            supported,
            jar,
            helpers,
            Reasons.DRIVER_LOAD_FAILED,
            e.getClass().getSimpleName());
      }
      try {
        Driver d =
            Class.forName(className, true, loader)
                .asSubclass(Driver.class)
                .getDeclaredConstructor()
                .newInstance();
        l = new Loaded(d, loader, fingerprint, ++generation);
        loaded.put(k, l);
        LOG.info(
            "Loaded the {} JDBC driver {} from the driver directory ({} jar(s))",
            vendor.key(),
            jar.version() == null ? "(unknown version)" : jar.version(),
            used.size());
      } catch (ReflectiveOperationException | LinkageError | ClassCastException e) {
        closeQuietly(loader);
        LOG.warn(
            "A {} JDBC driver of the driver directory could not be loaded: {}",
            vendor.key(),
            e.getClass().getSimpleName());
        return new Candidate(
            jar.file(),
            vendor,
            "directory",
            className,
            jar.version(),
            supported,
            jar,
            helpers,
            Reasons.DRIVER_LOAD_FAILED,
            e.getClass().getSimpleName());
      }
    }
    return new Candidate(
        jar.file(),
        vendor,
        "directory",
        className,
        jar.version(),
        supported,
        jar,
        helpers,
        null,
        null);
  }

  /** The helpers of a driver jar: Oracle {@code orai18n} of the same major version (or unknown). */
  private static List<JarInfo> helpersFor(JarInfo driver, List<JarInfo> helpers) {
    int[] d = DriverSupport.parse(driver.version());
    List<JarInfo> out = new ArrayList<>();
    for (JarInfo h : helpers) {
      int[] v = DriverSupport.parse(h.version());
      if (d == null || v == null || d[0] == v[0]) {
        out.add(h);
      }
    }
    return out;
  }

  private static String driverClass(Vendor vendor) {
    return switch (vendor) {
      case POSTGRESQL -> PG_DRIVER;
      case SQLSERVER -> MSSQL_DRIVER;
      case MYSQL -> MYSQL_DRIVER;
      case ORACLE -> ORACLE_DRIVER;
    };
  }

  private List<JarInfo> listJars(boolean insecureDir) {
    List<Path> files = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.jar")) {
      for (Path p : stream) {
        files.add(p);
      }
    } catch (IOException | SecurityException e) {
      return List.of();
    }
    files.sort(Comparator.comparing(p -> p.getFileName().toString()));
    List<JarInfo> out = new ArrayList<>();
    int read = 0;
    for (Path p : files) {
      String name = p.getFileName().toString();
      if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
        out.add(new JarInfo(name, 0, null, null, null, JarRole.IGNORED, "not_regular_file"));
        continue;
      }
      if (read >= MAX_JARS) {
        out.add(new JarInfo(name, 0, null, null, null, JarRole.IGNORED, "limit_reached"));
        continue;
      }
      read++;
      out.add(inspect(p, name, insecureDir));
    }
    return out;
  }

  private JarInfo inspect(Path p, String name, boolean insecureDir) {
    long size;
    try {
      size = Files.size(p);
    } catch (IOException e) {
      return new JarInfo(name, 0, null, null, null, JarRole.IGNORED, "unreadable");
    }
    if (size > MAX_JAR_BYTES) {
      return new JarInfo(name, size, null, null, null, JarRole.IGNORED, "too_large");
    }
    String sha256;
    Vendor vendor = null;
    JarRole role = JarRole.IGNORED;
    String note = "not_a_driver";
    String version = null;
    try {
      sha256 = sha256(p);
      try (JarFile jar = new JarFile(p.toFile(), false)) {
        if (jar.getEntry("com/mysql/cj/jdbc/Driver.class") != null) {
          vendor = Vendor.MYSQL;
          role = JarRole.DRIVER;
        } else if (jar.getEntry("oracle/jdbc/OracleDriver.class") != null) {
          vendor = Vendor.ORACLE;
          role = JarRole.DRIVER;
        } else if (jar.getEntry("org/postgresql/Driver.class") != null) {
          vendor = Vendor.POSTGRESQL;
          role = JarRole.DRIVER;
        } else if (jar.getEntry("com/microsoft/sqlserver/jdbc/SQLServerDriver.class") != null) {
          vendor = Vendor.SQLSERVER;
          role = JarRole.DRIVER;
        } else if (jar.stream()
            .limit(5_000)
            .anyMatch(e -> e.getName().startsWith("oracle/i18n/"))) {
          vendor = Vendor.ORACLE;
          role = JarRole.HELPER;
        } else if (jar.getEntry("org/mariadb/jdbc/Driver.class") != null
            || jar.getEntry("com/mysql/jdbc/Driver.class") != null) {
          // MariaDB Connector/J and the end-of-life Connector/J 5.1: not supported.
          vendor = Vendor.MYSQL;
          note = "unsupported_driver";
        }
        if (role != JarRole.IGNORED) {
          note = null;
        }
        version = manifestVersion(jar.getManifest());
      }
    } catch (IOException | SecurityException e) {
      return new JarInfo(name, size, null, null, null, JarRole.IGNORED, "unreadable");
    }
    if (version == null) {
      Matcher m = FILE_VERSION.matcher(name);
      if (m.find()) {
        version = m.group(1);
      }
    }
    if (role != JarRole.IGNORED && (insecureDir || writableByOthers(p))) {
      return new JarInfo(name, size, sha256, version, vendor, role, INSECURE);
    }
    return new JarInfo(name, size, sha256, version, vendor, role, note);
  }

  private void retire(String k, Instant now) {
    Loaded l = loaded.remove(k);
    if (l != null && l.loader != null) {
      retired.add(new Retired(l.loader, now.plus(RETIRE_AFTER)));
    }
  }

  private void closeRetired(Instant now) {
    retired.removeIf(
        r -> {
          if (!r.closeAt.isAfter(now)) {
            closeQuietly(r.loader);
            return true;
          }
          return false;
        });
  }

  private static String key(Vendor vendor, String id) {
    return vendor.key() + ":" + id;
  }

  private static @Nullable String version(Driver driver) {
    Package p = driver.getClass().getPackage();
    String v = p == null ? null : p.getImplementationVersion();
    return v == null ? driver.getMajorVersion() + "." + driver.getMinorVersion() : v;
  }

  private static @Nullable String manifestVersion(@Nullable Manifest manifest) {
    if (manifest == null) {
      return null;
    }
    Attributes a = manifest.getMainAttributes();
    for (String key :
        List.of("Implementation-Version", "Bundle-Version", "Specification-Version")) {
      String v = a.getValue(key);
      if (v != null && !v.isBlank() && v.length() <= 64) {
        return v.strip();
      }
    }
    return null;
  }

  private static String sha256(Path p) throws IOException {
    MessageDigest md;
    try {
      md = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    try (InputStream in = Files.newInputStream(p)) {
      byte[] buffer = new byte[65_536];
      int n;
      while ((n = in.read(buffer)) > 0) {
        md.update(buffer, 0, n);
      }
    }
    return HexFormat.of().formatHex(md.digest());
  }

  /** Whether a POSIX file or directory is writable by group or others (false elsewhere). */
  static boolean writableByOthers(Path p) {
    PosixFileAttributeView view =
        Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (view == null) {
      return false;
    }
    try {
      Set<PosixFilePermission> perms = view.readAttributes().permissions();
      return perms.contains(PosixFilePermission.GROUP_WRITE)
          || perms.contains(PosixFilePermission.OTHERS_WRITE);
    } catch (IOException e) {
      return true;
    }
  }

  private static String fingerprint(List<JarInfo> jars) {
    StringBuilder b = new StringBuilder();
    for (JarInfo j : jars) {
      b.append(j.file())
          .append('|')
          .append(j.sizeBytes())
          .append('|')
          .append(j.sha256())
          .append(';');
    }
    return b.toString();
  }

  /** Newest version first (dotted versions compared numerically segment by segment). */
  static int newestFirst(String a, String b) {
    return -compareVersions(a, b);
  }

  /** Compares dotted versions numerically segment by segment. */
  static int compareVersions(String a, String b) {
    String[] x = a.split("[.\\-_]", -1);
    String[] y = b.split("[.\\-_]", -1);
    for (int i = 0; i < Math.max(x.length, y.length); i++) {
      String s = i < x.length ? x[i] : "0";
      String t = i < y.length ? y[i] : "0";
      int c;
      if (s.matches("\\d{1,9}") && t.matches("\\d{1,9}")) {
        c = Integer.compare(Integer.parseInt(s), Integer.parseInt(t));
      } else {
        c = s.compareTo(t);
      }
      if (c != 0) {
        return c;
      }
    }
    return 0;
  }

  private static void closeQuietly(@Nullable URLClassLoader loader) {
    if (loader == null) {
      return;
    }
    try {
      loader.close();
    } catch (IOException e) {
      LOG.debug("Closing a driver class loader failed: {}", e.getClass().getSimpleName());
    }
  }

  /** A loaded driver. */
  private record Loaded(
      Driver driver, @Nullable URLClassLoader loader, String fingerprint, long generation) {}

  private record Retired(URLClassLoader loader, Instant closeAt) {}
}
