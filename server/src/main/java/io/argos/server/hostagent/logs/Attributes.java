/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

/**
 * The attribute keys of host agent log lines (ADR-0011 C-340, docs/23 section 4): the {@code
 * logs.attributes} map of ClickHouse V011 and the {@code attributes} of a log row in the API.
 * Values are text, at most {@value #MAX_VALUE} characters, masked like the message.
 */
public final class Attributes {

  /** Longest attribute value. */
  public static final int MAX_VALUE = 1024;

  /** Most attributes of one line. */
  public static final int MAX_ATTRIBUTES = 32;

  // nginx access log (combined and extensions)

  /** The client address ({@code $remote_addr}), by the server's IP mode. */
  public static final String CLIENT_IP = "network.client.ip";

  /** The request method. */
  public static final String METHOD = "http.method";

  /** The request path without its query. */
  public static final String PATH = "http.path";

  /** The response status. */
  public static final String STATUS = "http.status";

  /** {@code 1xx} to {@code 5xx} or {@code other}. */
  public static final String STATUS_CLASS = "http.status_class";

  /** {@code $body_bytes_sent}. */
  public static final String BYTES_SENT = "http.bytes_sent";

  /** {@code $http_referer} without its query. */
  public static final String REFERER = "http.referer";

  /** {@code $http_user_agent}. */
  public static final String USER_AGENT = "http.user_agent";

  /** {@code $request_time} in seconds as written. */
  public static final String REQUEST_TIME = "nginx.request_time";

  /** {@code $upstream_response_time} as written (several values for several upstreams). */
  public static final String UPSTREAM_RESPONSE_TIME = "nginx.upstream_response_time";

  /** {@code $upstream_connect_time}. */
  public static final String UPSTREAM_CONNECT_TIME = "nginx.upstream_connect_time";

  /** {@code $upstream_header_time}. */
  public static final String UPSTREAM_HEADER_TIME = "nginx.upstream_header_time";

  /** {@code $upstream_addr}, addresses by the server's IP mode. */
  public static final String UPSTREAM_ADDR = "nginx.upstream_addr";

  /** {@code $upstream_status}. */
  public static final String UPSTREAM_STATUS = "nginx.upstream_status";

  /** {@code $request_length}. */
  public static final String REQUEST_LENGTH = "http.request_length";

  /** {@code X-Forwarded-For}, addresses by the server's IP mode. */
  public static final String FORWARDED_FOR = "http.x_forwarded_for";

  // nginx error log

  /** The nginx severity ({@code debug} to {@code emerg}). */
  public static final String SEVERITY = "log.severity";

  /** Why an upstream failed ({@code connection_refused}, {@code timed_out} ...). */
  public static final String UPSTREAM_FAILURE = "nginx.upstream_failure";

  /** The upstream URL of an error line without its query, address by the IP mode. */
  public static final String UPSTREAM = "nginx.upstream";

  /** The {@code server:} name of an error line. */
  public static final String SERVER_NAME = "nginx.server";

  /** The {@code host:} header of an error line. */
  public static final String HOST_HEADER = "http.host";

  // journal

  /** The systemd unit. */
  public static final String UNIT = "journald.unit";

  /** The syslog identifier. */
  public static final String IDENTIFIER = "syslog.identifier";

  /** The syslog priority 0 to 7. */
  public static final String PRIORITY = "syslog.priority";

  private Attributes() {}
}
