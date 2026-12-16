/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.session;

import io.argos.server.api.error.ErrorBodyWriter;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.token.SecureTokens;
import io.argos.server.web.security.ApiFilter;
import io.argos.server.web.security.FilterOrder;
import io.argos.server.web.security.IpRateLimitFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * CSRF protection of the REST API ({@link FilterOrder#CSRF}, 16 §7.6, 14 §2.2, SEC-43, DSN-16-11).
 * POST, PUT, PATCH and DELETE need all of:
 *
 * <ol>
 *   <li>{@code Sec-Fetch-Site} is not {@code cross-site};
 *   <li>{@code Origin}, or {@code Referer} when {@code Origin} is absent, is the origin of {@code
 *       argos.web.public-url} ({@link PublicOrigin}); a request with neither is refused;
 *   <li>the {@value SessionCookies#CSRF_HEADER} header equals the {@value
 *       SessionCookies#CSRF_COOKIE} cookie (double submit, compared in constant time), except on
 *       login and setup ({@link #TOKEN_EXEMPT}): their first request has no cookie yet, so they
 *       pass rules 1 and 2 only.
 * </ol>
 *
 * Failure: 403 {@code csrf_invalid}. Paths are compared as received, so a differently encoded path
 * never gains an exemption.
 *
 * <p>Outside this filter: {@value io.argos.server.web.security.IpRateLimitFilter#CSP_REPORT_PATH}
 * ({@link #NOT_A_SESSION_REQUEST}): browsers send CSP reports without custom headers, the endpoint
 * acts on nothing but a counter and is limited by size and rate (16 §9.9). {@code POST
 * /api/v1/events} with {@code Authorization: Bearer ...} ({@link #isAgentTokenEvent}, 14 §2.2, 02
 * C-12, WO-26): an application's agent token authenticates it, not the session cookies, and Spring
 * MVC dispatches every request with an {@code Authorization} header to the token handler, which
 * ignores the cookies; a browser cannot add the header across origins without a CORS preflight,
 * which the server refuses. {@code POST /api/v1/host-agent/settings/status} with {@code
 * Authorization: Bearer ...} ({@link #isHostTokenStatus}, docs/27 section 3.3.11, ADR-0011 C-342,
 * SEC-145): the status report of a host agent's settings sync, authenticated by the host token the
 * same way; the handler never reads cookies and never sets one. {@code POST /api/v1/enroll} ({@link
 * #isEnrollment}, docs/27 section 3.3.14, ADR-0011 C-346, SEC-147): the exchange of an enrollment
 * code by the installation bootstrap ({@code curl}), authenticated by the code in its JSON body;
 * the handler never reads cookies and never sets one, and its answer goes to the caller only (a
 * cross-site page cannot read it).
 */
@Component
public class CsrfFilter implements ApiFilter {

  /** Login (14 §4.1): Origin check only (16 §7.6). */
  public static final String LOGIN_PATH = IpRateLimitFilter.LOGIN_PATH;

  /** Creation of the first administrator (14 §4.1): Origin check only. */
  public static final String SETUP_ADMIN_PATH = IpRateLimitFilter.SETUP_PREFIX + "admin";

  /** Paths that pass the Origin check without a token. */
  static final Set<String> TOKEN_EXEMPT = Set.of(LOGIN_PATH, SETUP_ADMIN_PATH);

  /** Paths that no browser session stands behind. */
  static final Set<String> NOT_A_SESSION_REQUEST = Set.of(IpRateLimitFilter.CSP_REPORT_PATH);

  /** The one operation an agent token authenticates (14 §2.2, 14 §4.12). */
  static final String EVENTS_PATH = "/api/v1/events";

  /** The one state-changing operation a host token authenticates (docs/27 section 3.3.11). */
  static final String HOST_SETTINGS_STATUS_PATH = "/api/v1/host-agent/settings/status";

  /** The exchange of an enrollment code (docs/27 section 3.3.14). */
  static final String ENROLL_PATH = "/api/v1/enroll";

  private static final Logger LOG = LoggerFactory.getLogger(CsrfFilter.class);
  private static final Set<String> UNSAFE = Set.of("POST", "PUT", "PATCH", "DELETE");
  private static final String SEC_FETCH_SITE = "Sec-Fetch-Site";

  private final PublicOrigin origin;

  public CsrfFilter(PublicOrigin origin) {
    this.origin = origin;
  }

  @Override
  public int position() {
    return FilterOrder.CSRF;
  }

  @Override
  public void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    String path = path(request);
    if (UNSAFE.contains(request.getMethod())
        && !NOT_A_SESSION_REQUEST.contains(path)
        && !isAgentTokenEvent(request, path)
        && !isHostTokenStatus(request, path)
        && !isEnrollment(request, path)) {
      Optional<String> refusal = refusal(request, path);
      if (refusal.isPresent()) {
        LOG.debug("CSRF check failed: {}", refusal.get());
        ErrorBodyWriter.write(request, response, ErrorCode.CSRF_INVALID);
        return;
      }
    }
    chain.doFilter(request, response);
  }

  /** Why a state-changing request is refused: a fixed reason name, never request data. */
  private Optional<String> refusal(HttpServletRequest request, String path) {
    String site = request.getHeader(SEC_FETCH_SITE);
    if (site != null && "cross-site".equals(site.strip().toLowerCase(Locale.ROOT))) {
      return Optional.of("cross_site");
    }
    String originHeader = request.getHeader("Origin");
    boolean sameOrigin =
        originHeader != null
            ? origin.matchesOrigin(originHeader)
            : origin.matchesUrl(request.getHeader("Referer"));
    if (!sameOrigin) {
      return Optional.of("origin");
    }
    if (TOKEN_EXEMPT.contains(path)) {
      return Optional.empty();
    }
    Optional<String> cookie = SessionCookies.read(request, SessionCookies.CSRF_COOKIE);
    if (cookie.isEmpty() || !SecureTokens.looksLikeToken(cookie.get())) {
      return Optional.of("no_cookie");
    }
    if (!SecureTokens.constantTimeEquals(
        cookie.get(), request.getHeader(SessionCookies.CSRF_HEADER))) {
      return Optional.of("token_mismatch");
    }
    return Optional.empty();
  }

  /**
   * Whether the request is {@code POST /api/v1/events} with an {@code Authorization: Bearer}
   * header: the agent-token path of 14 §2.2, authenticated by the token, not by cookies.
   */
  static boolean isAgentTokenEvent(HttpServletRequest request, String path) {
    if (!"POST".equals(request.getMethod()) || !EVENTS_PATH.equals(path)) {
      return false;
    }
    String authorization = request.getHeader("Authorization");
    return authorization != null && authorization.startsWith("Bearer ");
  }

  /**
   * Whether the request is {@code POST /api/v1/host-agent/settings/status} with an {@code
   * Authorization: Bearer} header: the host-token path of docs/27 section 3.3.11, authenticated by
   * the host token, not by cookies.
   */
  static boolean isHostTokenStatus(HttpServletRequest request, String path) {
    if (!"POST".equals(request.getMethod()) || !HOST_SETTINGS_STATUS_PATH.equals(path)) {
      return false;
    }
    String authorization = request.getHeader("Authorization");
    return authorization != null && authorization.startsWith("Bearer ");
  }

  /**
   * Whether the request is {@code POST /api/v1/enroll}: the enrollment code exchange of docs/27
   * section 3.3.14, authenticated by the code, not by cookies.
   */
  static boolean isEnrollment(HttpServletRequest request, String path) {
    return "POST".equals(request.getMethod()) && ENROLL_PATH.equals(path);
  }

  private static String path(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String context = request.getContextPath();
    return context != null && !context.isEmpty() && uri.startsWith(context)
        ? uri.substring(context.length())
        : uri;
  }
}
