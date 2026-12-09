/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The version of a MySQL-compatible server as the collectors need it (docs/21 section 5.5): the
 * release (major, minor, patch), whether it is MariaDB (outside the formal range: its capabilities
 * are reported as they are) and whether it is Amazon Aurora MySQL (an {@code aurora_version}
 * variable).
 *
 * @param major the major release (5, 8, 9; MariaDB 10, 11)
 * @param minor the minor release
 * @param patch the patch release
 * @param mariadb whether the server is MariaDB
 * @param aurora the Aurora MySQL version ({@code @@aurora_version}), or null when not Aurora
 */
public record MysqlVersion(
    int major, int minor, int patch, boolean mariadb, @Nullable String aurora) {

  private static final Pattern RELEASE =
      Pattern.compile("(\\d{1,3})\\.(\\d{1,3})(?:\\.(\\d{1,4}))?");

  /** The newest release line when nothing is known (install SQL without a version). */
  public static final MysqlVersion NEWEST = new MysqlVersion(8, 4, 0, false, null);

  /**
   * Parses {@code VERSION()} ({@code 8.4.3}, {@code 5.7.44-log}, {@code 11.4.4-MariaDB-ubu2404},
   * {@code 5.5.5-10.6.5-MariaDB} as some proxies print it).
   *
   * @param version {@code VERSION()}
   * @param comment {@code @@version_comment}, or null
   * @param aurora {@code @@aurora_version}, or null when the server has none
   */
  public static MysqlVersion parse(
      @Nullable String version, @Nullable String comment, @Nullable String aurora) {
    String v = version == null ? "" : version.strip();
    boolean maria =
        v.toLowerCase(Locale.ROOT).contains("mariadb")
            || (comment != null && comment.toLowerCase(Locale.ROOT).contains("mariadb"));
    if (maria && v.startsWith("5.5.5-")) {
      v = v.substring("5.5.5-".length());
    }
    Matcher m = RELEASE.matcher(v);
    if (!m.lookingAt()) {
      return new MysqlVersion(0, 0, 0, maria, blankToNull(aurora));
    }
    int patch = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
    return new MysqlVersion(
        Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)),
        patch,
        maria,
        blankToNull(aurora));
  }

  /**
   * The version of a {@code major.minor} text (the {@code version} fact of the {@code connection}
   * item), or {@link #NEWEST} for null or an unreadable text. Major 10 and later are MariaDB.
   */
  public static MysqlVersion ofMajorMinor(@Nullable String majorMinor) {
    if (majorMinor == null) {
      return NEWEST;
    }
    Matcher m = RELEASE.matcher(majorMinor.strip());
    if (!m.lookingAt()) {
      return NEWEST;
    }
    int major = Integer.parseInt(m.group(1));
    int minor = Integer.parseInt(m.group(2));
    // An unknown patch is taken as the newest of the line: features of a later patch (8.0.28
    // SUM_CPU_TIME) are probed at run time anyway.
    return new MysqlVersion(major, minor, 999, major >= 10, null);
  }

  /** Whether the release is at least {@code major.minor.patch} (MariaDB compares as itself). */
  public boolean atLeast(int major, int minor, int patch) {
    if (this.major != major) {
      return this.major > major;
    }
    if (this.minor != minor) {
      return this.minor > minor;
    }
    return this.patch >= patch;
  }

  /** Whether the server is Aurora MySQL. */
  public boolean isAurora() {
    return aurora != null;
  }

  /**
   * Whether this is a MySQL release with the 8.0 data dictionary features ({@code data_locks},
   * {@code variables_info}, {@code QUERY_SAMPLE_TEXT}); MariaDB never.
   */
  public boolean mysql80() {
    return !mariadb && major >= 8;
  }

  /** Whether {@code SHOW REPLICA STATUS} exists (MySQL 8.0.22+, MariaDB 10.5.1+). */
  public boolean replicaStatus() {
    return mariadb ? atLeast(10, 5, 1) : atLeast(8, 0, 22);
  }

  /**
   * The release a setup script is written for: {@code serverVersion} as the operator or the {@code
   * connection} item gives it ({@code 8.4}, {@code 5.7.44-log}, {@code 11.4.4-MariaDB}), {@link
   * #NEWEST} when null or unreadable. A bare {@code major.minor} is the newest patch of the line;
   * major 10 and later are MariaDB.
   */
  public static MysqlVersion ofSetting(@Nullable String serverVersion) {
    if (serverVersion == null || serverVersion.isBlank()) {
      return NEWEST;
    }
    String s = serverVersion.strip();
    if (s.matches("\\d{1,3}\\.\\d{1,3}")) {
      return ofMajorMinor(s);
    }
    MysqlVersion v = parse(s, null, null);
    if (v.major == 0) {
      return NEWEST;
    }
    return v.major >= 10 && !v.mariadb
        ? new MysqlVersion(v.major, v.minor, v.patch, true, null)
        : v;
  }

  /** {@code major.minor}. */
  public String majorMinor() {
    return major + "." + minor;
  }

  @Override
  public String toString() {
    return major
        + "."
        + minor
        + "."
        + patch
        + (mariadb ? " MariaDB" : "")
        + (aurora == null ? "" : " Aurora " + aurora);
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return s == null || s.isBlank() ? null : s.strip();
  }
}
