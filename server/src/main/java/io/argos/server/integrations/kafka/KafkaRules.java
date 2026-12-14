/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.TargetRules.Invalid;
import io.argos.server.integrations.kafka.KafkaSettings.SaslMechanism;
import io.argos.server.integrations.kafka.KafkaSettings.Security;
import io.argos.server.integrations.kafka.KafkaSettings.WatchedTopic;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;

/**
 * The validation and limits of a Kafka cluster registration (docs/27 section 3.2.1, SEC-140,
 * SEC-141). A failed field throws {@link Invalid} with the API field name and a code.
 */
public final class KafkaRules {

  private KafkaRules() {}

  /** Registered clusters at most. */
  public static final int MAX_CLUSTERS = 50;

  /** Bootstrap servers of one cluster at most. */
  public static final int MAX_BOOTSTRAP = 10;

  /** Characters of a name. */
  public static final int MAX_NAME = 64;

  /** Characters of a SASL user name. */
  public static final int MAX_USERNAME = 256;

  /** Characters of a filter or watched topic regular expression. */
  public static final int MAX_REGEX = 256;

  /** Watched topic entries at most. */
  public static final int MAX_WATCHED = 50;

  /** Teams of one cluster at most. */
  public static final int MAX_TEAMS = 16;

  /** Shortest poll interval (seconds). */
  public static final int MIN_INTERVAL = 15;

  /** Longest poll interval (seconds). */
  public static final int MAX_INTERVAL = 300;

  /** Default poll interval (seconds). */
  public static final int DEFAULT_INTERVAL = 30;

  /** Shortest stall window (seconds). */
  public static final int MIN_STALL_WINDOW = 60;

  /** Longest stall window (seconds). */
  public static final int MAX_STALL_WINDOW = 3_600;

  /** Default stall window (seconds, docs/27 section 2.2). */
  public static final int DEFAULT_STALL_WINDOW = 300;

  /** Shortest allowed stop of a watched topic (seconds). */
  public static final int MIN_MAX_IDLE = 60;

  /** Longest allowed stop of a watched topic (seconds, a day). */
  public static final int MAX_MAX_IDLE = 86_400;

  /** Default allowed stop of a watched topic (seconds, docs/27 section 3.2.1). */
  public static final int DEFAULT_MAX_IDLE = 600;

  /** Expected brokers at most. */
  public static final int MAX_EXPECTED_BROKERS = 1_000;

  /** Topics of one poll at most (docs/27 section 3.2.2; beyond: the first ones by name). */
  public static final int MAX_TOPICS = 2_000;

  /** Consumer groups of one poll at most (docs/27 section 3.2.2). */
  public static final int MAX_GROUPS = 500;

  /** Partitions of one poll at most (docs/27 section 3.2.2). */
  public static final int MAX_PARTITIONS = 50_000;

  private static final Pattern NAME_FORBIDDEN = Pattern.compile("[\\p{Cntrl}]");
  private static final Pattern ENV = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
  private static final Pattern TOPIC = Pattern.compile("[A-Za-z0-9._-]{1,249}");

  /** An MSK cluster ARN: {@code arn:<partition>:kafka:<region>:<account>:cluster/<name>/<uuid>}. */
  static final Pattern MSK_ARN =
      Pattern.compile(
          "arn:aws(?:-[a-z]+)*:kafka:[a-z]{2}(?:-[a-z]+){1,3}-[0-9]{1,2}:[0-9]{12}:cluster/"
              + "[A-Za-z0-9-]{1,64}/[A-Za-z0-9-]{1,64}");

  /** An IAM role ARN. */
  static final Pattern ROLE_ARN =
      Pattern.compile("arn:aws(?:-[a-z]+)*:iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]{1,512}");

  /** The display name: 1 to 64 characters without control characters. */
  public static String name(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid("name", "required");
    }
    String n = value.strip();
    if (n.length() > MAX_NAME || NAME_FORBIDDEN.matcher(n).find()) {
      throw new Invalid("name", "invalid");
    }
    return n;
  }

  /** The environment: absent, or letters, digits, {@code _.-} (1 to 64). */
  public static @Nullable String env(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String e = value.strip();
    if (!ENV.matcher(e).matches()) {
      throw new Invalid("env", "invalid");
    }
    return e;
  }

  /**
   * The bootstrap servers: 1 to {@value #MAX_BOOTSTRAP} {@code host:port} entries (an IPv6 address
   * in brackets), hosts as {@link TargetRules#host} (DNS names and IP literals, no unspecified,
   * multicast or broadcast address), duplicates dropped.
   */
  public static List<String> bootstrap(@Nullable List<String> values) {
    if (values == null || values.isEmpty()) {
      throw new Invalid("bootstrap_servers", "required");
    }
    if (values.size() > MAX_BOOTSTRAP) {
      throw new Invalid("bootstrap_servers", "max_" + MAX_BOOTSTRAP);
    }
    Set<String> out = new LinkedHashSet<>();
    for (String v : values) {
      out.add(server(v));
    }
    return List.copyOf(out);
  }

  private static String server(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid("bootstrap_servers", "invalid");
    }
    String s = value.strip();
    int colon = s.lastIndexOf(':');
    if (colon <= 0 || colon == s.length() - 1) {
      throw new Invalid("bootstrap_servers", "port_required");
    }
    String hostPart = s.substring(0, colon);
    if (hostPart.indexOf(':') >= 0 && !(hostPart.startsWith("[") && hostPart.endsWith("]"))) {
      throw new Invalid("bootstrap_servers", "invalid");
    }
    int port;
    try {
      port = Integer.parseInt(s.substring(colon + 1));
    } catch (NumberFormatException e) {
      throw new Invalid("bootstrap_servers", "invalid");
    }
    if (port < 1 || port > 65_535) {
      throw new Invalid("bootstrap_servers", "invalid");
    }
    String host;
    try {
      host = TargetRules.host(hostPart);
    } catch (Invalid e) {
      throw new Invalid("bootstrap_servers", e.code());
    }
    return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
  }

  /** The transport: required. */
  public static Security security(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid("security_protocol", "required");
    }
    Security s = Security.of(value);
    if (s == null) {
      throw new Invalid("security_protocol", "invalid");
    }
    return s;
  }

  /**
   * The SASL mechanism: required with {@code sasl_*}, refused otherwise; {@code aws_msk_iam} only
   * with {@code sasl_ssl} (MSK signs in over TLS only).
   */
  public static @Nullable SaslMechanism mechanism(@Nullable String value, Security security) {
    boolean sasl = security == Security.SASL_PLAINTEXT || security == Security.SASL_SSL;
    if (value == null || value.isBlank()) {
      if (sasl) {
        throw new Invalid("sasl_mechanism", "required");
      }
      return null;
    }
    if (!sasl) {
      throw new Invalid("sasl_mechanism", "not_applicable");
    }
    SaslMechanism m = SaslMechanism.of(value);
    if (m == null) {
      throw new Invalid("sasl_mechanism", "invalid");
    }
    if (m == SaslMechanism.AWS_MSK_IAM && security != Security.SASL_SSL) {
      throw new Invalid("sasl_mechanism", "requires_sasl_ssl");
    }
    return m;
  }

  /** The SASL user: required for SCRAM and PLAIN, refused otherwise. */
  public static @Nullable String username(@Nullable String value, @Nullable SaslMechanism m) {
    boolean needed = m != null && m != SaslMechanism.AWS_MSK_IAM;
    if (value == null || value.isEmpty()) {
      if (needed) {
        throw new Invalid("username", "required");
      }
      return null;
    }
    if (!needed) {
      throw new Invalid("username", "not_applicable");
    }
    if (value.length() > MAX_USERNAME
        || NAME_FORBIDDEN.matcher(value).find()
        || !value.equals(value.strip())) {
      throw new Invalid("username", "invalid");
    }
    return value;
  }

  /**
   * A new SASL password: as {@link TargetRules#password} (1 to 256 characters, no control
   * characters, never stripped); refused when the mechanism takes none.
   */
  public static String password(@Nullable String value, @Nullable SaslMechanism m) {
    if (m == null || m == SaslMechanism.AWS_MSK_IAM) {
      throw new Invalid("password", "not_applicable");
    }
    return TargetRules.password(value);
  }

  /** The CA bundle: optional, only with TLS. */
  public static @Nullable CaBundle caBundle(@Nullable String value, Security security) {
    if (value == null || value.isBlank()) {
      return null;
    }
    if (security != Security.SSL && security != Security.SASL_SSL) {
      throw new Invalid("ca_bundle", "requires_tls");
    }
    try {
      return CaBundle.parse(value);
    } catch (Invalid e) {
      throw e;
    } catch (RuntimeException e) {
      throw new Invalid("ca_bundle", "invalid");
    }
  }

  /** Host name verification: on by default; off only with TLS. */
  public static boolean verifyHostname(@Nullable Boolean value, Security security) {
    boolean v = value == null || value;
    if (!v && security != Security.SSL && security != Security.SASL_SSL) {
      throw new Invalid("tls_verify_hostname", "requires_tls");
    }
    return v;
  }

  /** The MSK cluster ARN: optional. */
  public static @Nullable String mskArn(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip();
    if (!MSK_ARN.matcher(v).matches()) {
      throw new Invalid("msk_cluster_arn", "invalid");
    }
    return v;
  }

  /** The IAM role of {@code AWS_MSK_IAM}: optional, only with it. */
  public static @Nullable String roleArn(@Nullable String value, @Nullable SaslMechanism m) {
    if (value == null || value.isBlank()) {
      return null;
    }
    if (m != SaslMechanism.AWS_MSK_IAM) {
      throw new Invalid("aws_role_arn", "requires_aws_msk_iam");
    }
    String v = value.strip();
    if (!ROLE_ARN.matcher(v).matches()) {
      throw new Invalid("aws_role_arn", "invalid");
    }
    return v;
  }

  /** The poll interval: {@value #DEFAULT_INTERVAL} when absent. */
  public static int interval(@Nullable Integer value) {
    return range("interval_seconds", value, DEFAULT_INTERVAL, MIN_INTERVAL, MAX_INTERVAL);
  }

  /** The stall window: {@value #DEFAULT_STALL_WINDOW} when absent. */
  public static int stallWindow(@Nullable Integer value) {
    return range(
        "stall_window_seconds", value, DEFAULT_STALL_WINDOW, MIN_STALL_WINDOW, MAX_STALL_WINDOW);
  }

  /** The expected broker count: optional, 1 to {@value #MAX_EXPECTED_BROKERS}. */
  public static @Nullable Integer expectedBrokers(@Nullable Integer value) {
    if (value == null || value == 0) {
      return null;
    }
    if (value < 1 || value > MAX_EXPECTED_BROKERS) {
      throw new Invalid("expected_brokers", "invalid");
    }
    return value;
  }

  /** A filter: absent, or a regular expression of at most {@value #MAX_REGEX} characters. */
  public static @Nullable String regex(String field, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip();
    if (v.length() > MAX_REGEX) {
      throw new Invalid(field, "too_long");
    }
    try {
      Pattern.compile(v);
    } catch (PatternSyntaxException e) {
      throw new Invalid(field, "invalid_regex");
    }
    return v;
  }

  /**
   * One watched topic entry as the API gives it.
   *
   * @param topic a topic name ({@code [A-Za-z0-9._-]{1,249}})
   * @param regex a regular expression instead of a name
   * @param maxIdleSeconds the allowed stop, {@value #DEFAULT_MAX_IDLE} when absent
   */
  public record WatchedInput(
      @Nullable String topic, @Nullable String regex, @Nullable Integer maxIdleSeconds) {}

  /** The inflow watch: at most {@value #MAX_WATCHED} entries, each a name or a regex. */
  public static List<WatchedTopic> watched(@Nullable List<WatchedInput> values) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    if (values.size() > MAX_WATCHED) {
      throw new Invalid("watched_topics", "max_" + MAX_WATCHED);
    }
    List<WatchedTopic> out = new ArrayList<>();
    for (WatchedInput w : values) {
      if (w == null) {
        throw new Invalid("watched_topics", "invalid");
      }
      boolean hasTopic = w.topic() != null && !w.topic().isBlank();
      boolean hasRegex = w.regex() != null && !w.regex().isBlank();
      if (hasTopic == hasRegex) {
        throw new Invalid("watched_topics", "topic_or_regex");
      }
      int maxIdle =
          range("watched_topics", w.maxIdleSeconds(), DEFAULT_MAX_IDLE, MIN_MAX_IDLE, MAX_MAX_IDLE);
      if (hasTopic) {
        String t = w.topic().strip();
        if (!TOPIC.matcher(t).matches()) {
          throw new Invalid("watched_topics", "invalid_topic");
        }
        out.add(new WatchedTopic(t, false, maxIdle));
      } else {
        out.add(new WatchedTopic(regex("watched_topics", w.regex()), true, maxIdle));
      }
    }
    return List.copyOf(out);
  }

  private static int range(String field, @Nullable Integer value, int dflt, int min, int max) {
    if (value == null) {
      return dflt;
    }
    if (value < min || value > max) {
      throw new Invalid(field, "out_of_range");
    }
    return value;
  }
}
