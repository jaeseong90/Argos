/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import org.jspecify.annotations.Nullable;

/**
 * Turns a connection or query failure into a reason code, its hint and a scrubbed detail (ADR-0011
 * C-295 (4), SEC-100 (1)). The vendors' SQL states and error codes come first, then the exception
 * chain (unknown host, refused, timeout, TLS), then the messages of the chain (SQL Server and
 * Oracle often wrap the cause into the message only).
 *
 * <p>The detail is the database's or driver's message, one line, at most {@value #MAX_DETAIL}
 * characters, with every occurrence of the password (also URL-encoded) and anything that looks like
 * {@code password=...} replaced by {@code ****}. It is shown to administrators only.
 */
public final class FailureClassifier {
  private FailureClassifier() {}

  /** Longest detail. */
  public static final int MAX_DETAIL = 300;

  /** Where the failure happened. */
  public enum Stage {
    /** Opening the connection (and the session settings). */
    CONNECT,
    /** A query of a collection item. */
    QUERY
  }

  /**
   * A classified failure.
   *
   * @param reason the reason code ({@link Reasons})
   * @param hint the hint of the reason
   * @param detail the scrubbed message, or null
   * @param connectionBroken whether the connection should be closed and opened again
   */
  public record Failure(
      String reason, String hint, @Nullable String detail, boolean connectionBroken) {}

  private static final Pattern PASSWORD_PAIR =
      Pattern.compile("(?i)(password|passwd|pwd)(\\s*[=:]\\s*)[^\\s;,&)\"']+");

  /** Classifies {@code failure}; {@code password} (may be null) is scrubbed from the detail. */
  public static Failure classify(
      Throwable failure, Vendor vendor, Stage stage, @Nullable String password) {
    String reason = reason(failure, vendor, stage);
    boolean broken =
        stage == Stage.CONNECT
            || switch (reason) {
              case Reasons.NETWORK_ERROR,
                  Reasons.CONNECT_TIMEOUT,
                  Reasons.CONNECT_REFUSED,
                  Reasons.SERVER_UNAVAILABLE,
                  Reasons.UNKNOWN_ERROR ->
                  true;
              default -> sqlStateClass(failure, "08");
            };
    return new Failure(reason, Reasons.hint(reason), detail(failure, password), broken);
  }

  /** The reason code of a failure. */
  static String reason(Throwable failure, Vendor vendor, Stage stage) {
    String byCode = byVendorCode(failure, vendor);
    if (byCode != null) {
      return byCode;
    }
    for (Throwable t : chain(failure)) {
      if (t instanceof UnknownHostException) {
        return Reasons.DNS_FAILED;
      }
      if (t instanceof ConnectException) {
        return Reasons.CONNECT_REFUSED;
      }
      if (t instanceof NoRouteToHostException) {
        return Reasons.CONNECT_TIMEOUT;
      }
      if (t instanceof CertificateException || isCertificateFailure(t)) {
        return Reasons.TLS_VERIFICATION_FAILED;
      }
      if (t instanceof SSLHandshakeException) {
        return isCertificateText(t.getMessage())
            ? Reasons.TLS_VERIFICATION_FAILED
            : Reasons.TLS_FAILED;
      }
      if (t instanceof SSLException) {
        return Reasons.TLS_FAILED;
      }
      if (t instanceof SocketTimeoutException) {
        return stage == Stage.CONNECT ? Reasons.CONNECT_TIMEOUT : Reasons.NETWORK_ERROR;
      }
      if (t instanceof SQLTimeoutException) {
        return stage == Stage.CONNECT ? Reasons.CONNECT_TIMEOUT : Reasons.QUERY_TIMEOUT;
      }
    }
    String text = allMessages(failure);
    if (isCertificateText(text)) {
      return Reasons.TLS_VERIFICATION_FAILED;
    }
    if (text.contains("unknownhostexception")) {
      return Reasons.DNS_FAILED;
    }
    if (text.contains("connection refused")) {
      return Reasons.CONNECT_REFUSED;
    }
    if (text.contains("timed out") || text.contains("timeout")) {
      return stage == Stage.CONNECT ? Reasons.CONNECT_TIMEOUT : Reasons.QUERY_TIMEOUT;
    }
    if (text.contains("ssl") || text.contains("tls") || text.contains("handshake")) {
      return Reasons.TLS_FAILED;
    }
    if (sqlStateClass(failure, "08")) {
      return stage == Stage.CONNECT ? Reasons.CONNECT_REFUSED : Reasons.NETWORK_ERROR;
    }
    if (sqlStateClass(failure, "42")) {
      return Reasons.PRIVILEGE_MISSING;
    }
    return Reasons.UNKNOWN_ERROR;
  }

  private static @Nullable String byVendorCode(Throwable failure, Vendor vendor) {
    for (Throwable t : chain(failure)) {
      if (!(t instanceof SQLException e)) {
        continue;
      }
      String state = e.getSQLState() == null ? "" : e.getSQLState();
      int code = e.getErrorCode();
      String message = lower(e.getMessage());
      String r =
          switch (vendor) {
            case POSTGRESQL -> postgres(state, message);
            case MYSQL -> mysql(code, state);
            case SQLSERVER -> sqlServer(code, message);
            case ORACLE -> oracle(code);
          };
      if (r != null) {
        return r;
      }
    }
    return null;
  }

  private static @Nullable String postgres(String state, String message) {
    return switch (state) {
      case "28P01" -> Reasons.AUTH_FAILED;
      case "28000" ->
          message.contains("no encryption") || message.contains("ssl off")
              ? Reasons.TLS_REQUIRED
              : Reasons.AUTH_FAILED;
      case "3D000" -> Reasons.DATABASE_NOT_FOUND;
      case "53300" -> Reasons.TOO_MANY_CONNECTIONS;
      case "57P03", "57P01", "57P02" -> Reasons.SERVER_UNAVAILABLE;
      case "57014" -> Reasons.QUERY_TIMEOUT;
      case "42501" -> Reasons.PRIVILEGE_MISSING;
      // pgjdbc localises its messages (the JVM locale): "SSL" is the one token every
      // translation keeps, and 08004 is the state of a server that answers 'N' to SSLRequest.
      case "08004" ->
          message.contains("ssl") ? Reasons.TLS_UNSUPPORTED : Reasons.SERVER_UNAVAILABLE;
      default -> null;
    };
  }

  private static @Nullable String mysql(int code, String state) {
    return switch (code) {
      case 1045 -> Reasons.AUTH_FAILED;
      case 1251 -> Reasons.DRIVER_INCOMPATIBLE;
      case 3118, 1862, 1820 -> Reasons.ACCOUNT_LOCKED;
      case 1049 -> Reasons.DATABASE_NOT_FOUND;
      case 1040, 1203 -> Reasons.TOO_MANY_CONNECTIONS;
      case 3159 -> Reasons.TLS_REQUIRED;
      case 1044, 1142, 1143, 1227 -> Reasons.PRIVILEGE_MISSING;
      case 3024, 1317 -> Reasons.QUERY_TIMEOUT;
      case 1053 -> Reasons.SERVER_UNAVAILABLE;
      default -> "28000".equals(state) ? Reasons.AUTH_FAILED : null;
    };
  }

  private static @Nullable String sqlServer(int code, String message) {
    return switch (code) {
      case 18456 -> Reasons.AUTH_FAILED;
      case 18486, 18487, 18488 -> Reasons.ACCOUNT_LOCKED;
      case 4060 -> Reasons.DATABASE_NOT_FOUND;
      case 229, 230, 297, 300 -> Reasons.PRIVILEGE_MISSING;
      case 1222 -> Reasons.QUERY_TIMEOUT;
      default -> {
        if (message.contains("login failed")) {
          yield Reasons.AUTH_FAILED;
        }
        if (message.contains("the query has timed out")) {
          yield Reasons.QUERY_TIMEOUT;
        }
        if (message.contains("the server does not support encryption")
            || message.contains("ssl is not supported")) {
          yield Reasons.TLS_UNSUPPORTED;
        }
        yield null;
      }
    };
  }

  private static @Nullable String oracle(int code) {
    return switch (code) {
      case 1017, 1005 -> Reasons.AUTH_FAILED;
      case 28040, 17401 -> Reasons.DRIVER_INCOMPATIBLE;
      case 28000, 28001 -> Reasons.ACCOUNT_LOCKED;
      case 12514, 12505 -> Reasons.SERVICE_NOT_FOUND;
      case 12541 -> Reasons.CONNECT_REFUSED;
      case 12170, 12535 -> Reasons.CONNECT_TIMEOUT;
      case 12516, 12518, 12519, 12520 -> Reasons.TOO_MANY_CONNECTIONS;
      case 1033, 1034, 1089 -> Reasons.SERVER_UNAVAILABLE;
      case 1031, 942, 1039 -> Reasons.PRIVILEGE_MISSING;
      case 1013 -> Reasons.QUERY_TIMEOUT;
      default -> null;
    };
  }

  private static boolean isCertificateFailure(Throwable t) {
    String name = t.getClass().getName();
    return name.endsWith("CertPathValidatorException")
        || name.endsWith("CertPathBuilderException")
        || name.endsWith("SunCertPathBuilderException");
  }

  private static boolean isCertificateText(@Nullable String text) {
    String m = lower(text);
    return m.contains("pkix path")
        || m.contains("unable to find valid certification path")
        || m.contains("no subject alternative")
        || m.contains("no name matching")
        || m.contains("failed to validate the server name")
        || m.contains("certificate_unknown")
        || m.contains("hostname in certificate didn't match")
        || m.contains("certificate does not match")
        || m.contains("self-signed certificate")
        || m.contains("self signed certificate");
  }

  private static boolean sqlStateClass(Throwable failure, String cls) {
    for (Throwable t : chain(failure)) {
      if (t instanceof SQLException e
          && e.getSQLState() != null
          && e.getSQLState().startsWith(cls)) {
        return true;
      }
    }
    return false;
  }

  private static String allMessages(Throwable failure) {
    StringBuilder b = new StringBuilder();
    for (Throwable t : chain(failure)) {
      b.append(' ').append(t.getClass().getSimpleName()).append(' ').append(t.getMessage());
    }
    return b.toString().toLowerCase(Locale.ROOT);
  }

  /** The scrubbed one-line message of the first exception of the chain that has one. */
  static @Nullable String detail(Throwable failure, @Nullable String password) {
    String message = null;
    for (Throwable t : chain(failure)) {
      if (t.getMessage() != null && !t.getMessage().isBlank()) {
        message = t.getMessage();
        break;
      }
    }
    if (message == null) {
      return failure.getClass().getSimpleName();
    }
    return scrub(message, password);
  }

  /** {@code text} on one line, without the password, cut to {@value #MAX_DETAIL} characters. */
  public static String scrub(String text, @Nullable String password) {
    String s = text;
    if (password != null && !password.isEmpty()) {
      s = s.replace(password, "****");
      String encoded = URLEncoder.encode(password, StandardCharsets.UTF_8);
      if (!encoded.equals(password)) {
        s = s.replace(encoded, "****");
      }
    }
    s = PASSWORD_PAIR.matcher(s).replaceAll("$1$2****");
    StringBuilder b = new StringBuilder(Math.min(s.length(), MAX_DETAIL + 1));
    for (int i = 0; i < s.length() && b.length() <= MAX_DETAIL; i++) {
      char c = s.charAt(i);
      b.append(Character.isISOControl(c) ? ' ' : c);
    }
    String one = b.toString().replaceAll(" {2,}", " ").strip();
    return one.length() > MAX_DETAIL ? one.substring(0, MAX_DETAIL - 1) + "…" : one;
  }

  /** The exception and its causes, each once, at most 20. */
  static List<Throwable> chain(Throwable failure) {
    List<Throwable> out = new ArrayList<>();
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable t = failure; t != null && out.size() < 20 && seen.add(t); t = t.getCause()) {
      out.add(t);
    }
    return out;
  }

  private static String lower(@Nullable String s) {
    return s == null ? "" : s.toLowerCase(Locale.ROOT);
  }
}
