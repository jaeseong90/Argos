/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The log path rules of the host's local policy that the server knows (ADR-0011 C-342 (4), {@code
 * deploy/host-agent/lib.sh} {@code ha_denied_path} and {@code ha_policy_path}): the fixed deny list
 * every host refuses whatever its policy says, and the default policy (log directories and log-like
 * file names) a host has unless {@code install.sh --allow-log-root} or {@code --allow-log-pattern}
 * widened it.
 *
 * <p>The server refuses a profile with a denied path or a path with a bracket expression (a host
 * refuses {@code [...]} in every remote log path: {@code *[access_log]*} holds the letters of a log
 * name pattern but matches almost any file; local install options keep {@code [...]}). A path
 * outside the default policy is only a warning: some hosts may allow it.
 */
public final class HostLogPolicy {

  /** The default allowed log directories. */
  public static final List<String> DEFAULT_ROOTS =
      List.of("/var/log", "/opt", "/srv", "/data", "/app", "/apps", "/home");

  /** The default log-like file name patterns (shell patterns). */
  public static final List<String> DEFAULT_PATTERNS =
      List.of("*.log", "*.out", "*.err", "*.txt", "*_log", "*access_log*", "catalina.*");

  private static final List<String> DENIED_PREFIXES =
      List.of(
          "/etc/shadow",
          "/etc/gshadow",
          "/proc/",
          "/sys/",
          "/dev/",
          "/run/",
          "/root/",
          "/etc/argos-host-agent/",
          "/var/lib/argos-host-agent/",
          "/opt/argos-host-agent/",
          "/var/log/btmp",
          "/var/log/wtmp",
          "/var/log/lastlog",
          "/var/log/faillog");

  private static final List<String> DENIED_SUFFIXES =
      List.of(".pem", ".key", ".p12", ".jks", ".keystore");

  /** The text of the {@code log_path_brackets} problem. */
  public static final String BRACKETS_MESSAGE =
      "a log path in remote settings may use the wildcards * ? and ** but not [ ] (a bracket"
          + " expression is allowed only in local install options)";

  private HostLogPolicy() {}

  /**
   * Whether a remote log path has a bracket expression, which every host refuses in remote settings
   * ({@code lib.sh ha_policy_path}).
   */
  public static boolean hasBrackets(String path) {
    return path.indexOf('[') >= 0 || path.indexOf(']') >= 0;
  }

  /** Whether every host refuses {@code path} (the fixed deny list). */
  public static boolean denied(String path) {
    if (path.equals("/root") || path.contains("/.ssh/")) {
      return true;
    }
    for (String p : DENIED_PREFIXES) {
      if (path.startsWith(p)) {
        return true;
      }
    }
    String base = path.substring(path.lastIndexOf('/') + 1);
    for (String s : DENIED_SUFFIXES) {
      if (base.endsWith(s)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Why a host with the default policy refuses {@code path}: {@code log_root_not_default} (not
   * under a default log directory) or {@code log_name_not_default} (the file name does not look
   * like a log), or null when it accepts it. The glob's last part is compared as text, as the host
   * does: {@code *.log} matches the pattern {@code *.log}, {@code *} does not.
   */
  public static @Nullable String defaultPolicyProblem(String path) {
    boolean underRoot = false;
    for (String root : DEFAULT_ROOTS) {
      if (path.startsWith(root + "/")) {
        underRoot = true;
        break;
      }
    }
    if (!underRoot) {
      return "log_root_not_default";
    }
    int slash = path.lastIndexOf('/');
    String base = path.substring(slash + 1);
    String dir = path.substring(0, slash);
    if (dir.equals("/var/log") && base.indexOf('.') < 0 && !hasWildcard(base)) {
      return null;
    }
    for (String pattern : DEFAULT_PATTERNS) {
      if (shellMatch(pattern, base)) {
        return null;
      }
    }
    return "log_name_not_default";
  }

  /** The text of a warning code. */
  public static String message(String code) {
    return switch (code) {
      case "log_root_not_default" ->
          "hosts refuse this path unless their local policy allows its directory (default"
              + " /var/log, /opt, /srv, /data, /app, /apps, /home; install.sh --allow-log-root)";
      case "log_name_not_default" ->
          "hosts refuse this file name unless their local policy allows it (default *.log, *.out,"
              + " *.err, *.txt, *_log, *access_log*, catalina.*; install.sh --allow-log-pattern)";
      default -> "hosts may refuse this path";
    };
  }

  /**
   * Whether a log file path matches a log glob as the collector's file receiver reads it
   * (doublestar rules): {@code *} any characters but {@code /}, {@code **} any directories, {@code
   * ?} one character but {@code /}, {@code [...]} a set.
   */
  public static boolean globMatches(String glob, String path) {
    StringBuilder re = new StringBuilder();
    for (int i = 0; i < glob.length(); i++) {
      char c = glob.charAt(i);
      if (c == '*') {
        if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
          if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
            re.append("(?:[^/]*/)*");
            i += 2;
          } else {
            re.append(".*");
            i += 1;
          }
        } else {
          re.append("[^/]*");
        }
      } else if (c == '?') {
        re.append("[^/]");
      } else if (c == '[') {
        int end = glob.indexOf(']', i + 2);
        if (end < 0) {
          re.append("\\[");
          continue;
        }
        String set = glob.substring(i + 1, end);
        re.append('[');
        if (set.startsWith("!") || set.startsWith("^")) {
          re.append('^');
          set = set.substring(1);
        }
        for (int k = 0; k < set.length(); k++) {
          char x = set.charAt(k);
          re.append(
              x == '\\' || x == '[' || x == ']' || x == '^' || x == '&'
                  ? "\\" + x
                  : String.valueOf(x));
        }
        re.append(']');
        i = end;
      } else if (Character.isLetterOrDigit(c) || c == '/' || c == '_') {
        re.append(c);
      } else {
        re.append('\\').append(c);
      }
    }
    try {
      return java.util.regex.Pattern.compile(re.toString()).matcher(path).matches();
    } catch (java.util.regex.PatternSyntaxException e) {
      return false;
    }
  }

  private static boolean hasWildcard(String s) {
    return s.indexOf('*') >= 0 || s.indexOf('?') >= 0 || s.indexOf('[') >= 0;
  }

  /**
   * A shell pattern match ({@code *}, {@code ?}, {@code [...]} with ranges and {@code !} or {@code
   * ^} negation) of {@code text}, whose own wildcard characters are plain characters.
   */
  static boolean shellMatch(String pattern, String text) {
    return match(pattern, 0, text, 0);
  }

  private static boolean match(String p, int pi, String t, int ti) {
    while (pi < p.length()) {
      char c = p.charAt(pi);
      if (c == '*') {
        for (int k = ti; k <= t.length(); k++) {
          if (match(p, pi + 1, t, k)) {
            return true;
          }
        }
        return false;
      }
      if (ti >= t.length()) {
        return false;
      }
      if (c == '?') {
        pi++;
        ti++;
        continue;
      }
      if (c == '[') {
        int end = p.indexOf(']', pi + 2);
        if (end > 0) {
          String set = p.substring(pi + 1, end);
          boolean negate = set.startsWith("!") || set.startsWith("^");
          if (negate) {
            set = set.substring(1);
          }
          if (inSet(set, t.charAt(ti)) == negate) {
            return false;
          }
          pi = end + 1;
          ti++;
          continue;
        }
      }
      if (c != t.charAt(ti)) {
        return false;
      }
      pi++;
      ti++;
    }
    return ti == t.length();
  }

  private static boolean inSet(String set, char ch) {
    for (int i = 0; i < set.length(); i++) {
      if (i + 2 < set.length() && set.charAt(i + 1) == '-') {
        if (ch >= set.charAt(i) && ch <= set.charAt(i + 2)) {
          return true;
        }
        i += 2;
      } else if (set.charAt(i) == ch) {
        return true;
      }
    }
    return false;
  }
}
