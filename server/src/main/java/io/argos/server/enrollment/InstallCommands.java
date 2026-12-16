/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import io.argos.server.auth.Sensitive;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The one-line installation commands of an enrollment code (docs/27 section 3.3.14 (5), (6),
 * ADR-0011 C-346). Every part is checked before it goes into a command, so a command never holds a
 * quote, a space inside a value or a shell metacharacter:
 *
 * <pre>
 * curl -fsSL &lt;url&gt;/install/host.sh | sudo sh -s -- --url &lt;url&gt; --code &lt;code&gt;
 * curl -fsSL &lt;url&gt;/install/java.sh | sudo sh -s -- --url &lt;url&gt; --code &lt;code&gt; [--user &lt;user&gt;]
 * </pre>
 *
 * The private CA variant adds {@code --cacert /path/to/argos-ca.pem} to curl and {@code --ca-file
 * /path/to/argos-ca.pem} to the bootstrap (the operator replaces the path).
 */
public final class InstallCommands {

  /** The placeholder of the CA file in the private CA variant. */
  public static final String CA_PLACEHOLDER = "/path/to/argos-ca.pem";

  /** The URL of this server ({@code lib.sh ha_check_api_url}). */
  public static final Pattern API_URL =
      Pattern.compile(
          "https?://(\\[[0-9A-Fa-f:.]{2,45}\\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?"
              + "(/[A-Za-z0-9._~/-]*)?");

  /** A POSIX user name that runs the application (not root). */
  public static final Pattern USER = Pattern.compile("[a-z_][a-z0-9_.-]{0,31}");

  private InstallCommands() {}

  /**
   * The URL as it goes into a command: checked, without a trailing slash.
   *
   * @param allowHttp whether {@code http://} is accepted (a server whose collector runs without
   *     TLS)
   * @return the URL, or null when it is not acceptable
   */
  public static @Nullable String url(@Nullable String url, boolean allowHttp) {
    if (url == null) {
      return null;
    }
    String u = url.strip();
    while (u.endsWith("/")) {
      u = u.substring(0, u.length() - 1);
    }
    if (!API_URL.matcher(u).matches() || (u.startsWith("http:") && !allowHttp)) {
      return null;
    }
    return u;
  }

  /** Whether {@code user} can be given as {@code --user}. */
  public static boolean validUser(@Nullable String user) {
    return user != null && USER.matcher(user).matches() && !user.equals("root");
  }

  /**
   * The command.
   *
   * @param kind {@code host} or {@code java}
   * @param url a URL checked by {@link #url}
   * @param code the enrollment code
   * @param user java: the {@code --user}, or null
   * @param privateCa whether to add the private CA options
   */
  public static String command(
      String kind, String url, @Sensitive String code, @Nullable String user, boolean privateCa) {
    String script = EnrollmentService.HOST.equals(kind) ? "host.sh" : "java.sh";
    StringBuilder b = new StringBuilder("curl -fsSL ");
    if (privateCa) {
      b.append("--cacert ").append(CA_PLACEHOLDER).append(' ');
    }
    b.append(url).append("/install/").append(script);
    b.append(" | sudo sh -s -- --url ").append(url).append(" --code ").append(code);
    if (EnrollmentService.JAVA.equals(kind) && user != null) {
      b.append(" --user ").append(user);
    }
    if (privateCa) {
      b.append(" --ca-file ").append(CA_PLACEHOLDER);
    }
    return b.toString();
  }
}
