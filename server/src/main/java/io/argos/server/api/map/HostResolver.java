/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import io.argos.server.storage.query.lookup.MapDirectory;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides whether an outgoing call host ({@code scheme://host:port}, the {@code ext_stat_*.host_id}
 * text, ADR-0010 C-142) is an instrumented Argos application (14 §4.8 map, F-U11). Rules, first
 * match wins, each one only when it names exactly one application:
 *
 * <ol>
 *   <li>an instance named {@code host:port} (the name an agent takes once it knows its connector
 *       port, 12 §4.3), host compared without case;
 *   <li>an instance whose reported host name is {@code host} and whose name ends in {@code :port};
 *   <li>an application named {@code host} in the caller's environment (the service name of a
 *       container platform's DNS, e.g. {@code http://payment-api:8080}).
 * </ol>
 *
 * A host without a port means the scheme's default (80 for http, 443 for https). Anything else
 * (load balancers, aliases, loopback addresses) stays an external node; the trace relation still
 * shows the call between the two applications when both are instrumented.
 */
final class HostResolver {

  /** {@code scheme://host[:port][/...]}; the host may be a bracketed IPv6 address. */
  private static final Pattern URL =
      Pattern.compile(
          "([A-Za-z][A-Za-z0-9+.-]*)://(\\[[^\\]/]*\\]|[^:/?#\\[\\]]+)(?::(\\d{1,5}))?.*");

  /**
   * An application as the resolution sees it.
   *
   * @param id application id
   * @param name name
   * @param env environment
   */
  record App(int id, String name, String env) {}

  private final Map<String, Set<Integer>> byInstanceName = new HashMap<>();
  private final Map<String, Set<Integer>> byHostPort = new HashMap<>();
  private final Map<String, Set<Integer>> byAppName = new HashMap<>();

  HostResolver(Collection<App> apps, List<MapDirectory.Endpoint> endpoints) {
    Set<Integer> known = new HashSet<>();
    for (App a : apps) {
      known.add(a.id());
      if (a.name() != null && a.env() != null) {
        byAppName
            .computeIfAbsent(key(a.env()) + "\n" + key(a.name()), k -> new HashSet<>())
            .add(a.id());
      }
    }
    for (MapDirectory.Endpoint e : endpoints) {
      if (!known.contains(e.appId()) || e.name() == null) {
        continue;
      }
      String name = key(e.name());
      byInstanceName.computeIfAbsent(name, k -> new HashSet<>()).add(e.appId());
      int colon = name.lastIndexOf(':');
      if (e.host() != null && colon > 0 && colon < name.length() - 1) {
        String port = name.substring(colon + 1);
        if (port.chars().allMatch(Character::isDigit)) {
          byHostPort
              .computeIfAbsent(key(e.host()) + ":" + port, k -> new HashSet<>())
              .add(e.appId());
        }
      }
    }
  }

  /**
   * The application a host resolves to for a caller in {@code callerEnv}, or 0.
   *
   * @param hostText the host text ({@code scheme://host:port}), may be null
   * @param callerEnv the caller's environment, may be null
   */
  int resolve(String hostText, String callerEnv) {
    if (hostText == null) {
      return 0;
    }
    Matcher m = URL.matcher(hostText.strip());
    if (!m.matches()) {
      return 0;
    }
    String scheme = key(m.group(1));
    String host = key(m.group(2));
    String port = m.group(3);
    if (port == null) {
      port =
          switch (scheme) {
            case "http" -> "80";
            case "https" -> "443";
            default -> null;
          };
    }
    if (port != null) {
      String hostPort = host + ":" + Integer.parseInt(port);
      int byName = single(byInstanceName.get(hostPort));
      if (byName != 0) {
        return byName;
      }
      int byHost = single(byHostPort.get(hostPort));
      if (byHost != 0) {
        return byHost;
      }
    }
    if (callerEnv != null) {
      return single(byAppName.get(key(callerEnv) + "\n" + host));
    }
    return 0;
  }

  private static int single(Set<Integer> apps) {
    return apps != null && apps.size() == 1 ? apps.iterator().next() : 0;
  }

  private static String key(String text) {
    return text.strip().toLowerCase(Locale.ROOT);
  }
}
