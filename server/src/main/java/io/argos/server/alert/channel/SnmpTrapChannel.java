/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The SNMP trap channel (12 §5.14.2, ADR-0011 C-317): one SNMPv2-Trap or InformRequest per item (at
 * most {@link #MAX_PDUS}; a notification of more items sends one summary), whose variables are
 * {@link SnmpTrapOids} under the channel's base OID and the same as {@code
 * docs/snmp/ARGOS-ALERT-MIB.txt}. This class has no SNMP4J type (24 §2.4): it builds the variables
 * and hands them to a {@link TrapTransport}.
 *
 * <p>Strings are OCTET STRINGs of UTF-8, each at most {@link #MAX_STRING_BYTES} bytes (cut at a
 * character boundary) with C0 control characters removed (16 §8.8); a PDU stays within {@link
 * #MAX_PDU_BYTES} (estimated): the title, then the labels, then the link are shortened first. The
 * receiver passes the destination validation before every send (16 §8.7). A retry resumes after the
 * PDUs already sent ({@link Progress}).
 *
 * <p>Outcome recorded: status 0 for a sent trap, the error-status of an inform's answer (0 is
 * success, anything else the failure {@code inform_error}).
 */
public final class SnmpTrapChannel implements NotificationChannel {

  /** PDUs per notification at most. */
  public static final int MAX_PDUS = AlertNotification.MAX_ITEMS;

  /** Longest string variable, bytes. */
  public static final int MAX_STRING_BYTES = 255;

  /** Largest PDU, bytes (estimated BER length: fits one Ethernet frame). */
  public static final int MAX_PDU_BYTES = 1400;

  private static final DateTimeFormatter STARTED_AT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx", Locale.ROOT);

  private final DestinationValidator validator;
  private final Supplier<TrapTransport> transport;

  /**
   * The channel.
   *
   * @param transport the sender, or a supplier of null when the SNMP engine is not available
   */
  public SnmpTrapChannel(DestinationValidator validator, Supplier<TrapTransport> transport) {
    this.validator = Objects.requireNonNull(validator, "validator");
    this.transport = Objects.requireNonNull(transport, "transport");
  }

  @Override
  public ChannelType type() {
    return ChannelType.SNMP_TRAP;
  }

  @Override
  public Outcome send(OpenChannel channel, ChannelMessage message) throws DeliveryException {
    return send(channel, message, new Progress());
  }

  @Override
  public Outcome send(OpenChannel channel, ChannelMessage message, Progress progress)
      throws DeliveryException {
    ChannelConfig.Snmp s = channel.config().snmp();
    if (s == null) {
      throw DeliveryException.permanent("secret_unavailable", null);
    }
    TrapTransport sender = transport.get();
    if (sender == null) {
      throw DeliveryException.permanent("snmp_unavailable", null);
    }
    List<Pdu> pdus = pdus(s, message);
    Outcome last = null;
    for (int i = progress.accepted(); i < pdus.size(); i++) {
      UdpDestination destination;
      try {
        destination = validator.validateUdp(s.host(), s.port());
      } catch (DestinationBlockedException e) {
        throw e.about("host");
      }
      Pdu pdu = pdus.get(i);
      TrapTransport.Result result =
          sender.send(
              new TrapTransport.Request(
                  channel.id(), destination, s, pdu.trapOid(), pdu.variables()));
      if (result.errorStatus() != 0) {
        throw DeliveryException.permanent("inform_error", result.errorStatus());
      }
      progress.accept();
      last = new Outcome(0, result.durationMs());
    }
    return last != null ? last : new Outcome(0, 0);
  }

  /** One notification: its {@code snmpTrapOID.0} and variables. */
  record Pdu(Oid trapOid, List<VarBind> variables) {}

  /** The PDUs of {@code message}: one per item, or one summary above {@link #MAX_PDUS} items. */
  static List<Pdu> pdus(ChannelConfig.Snmp s, ChannelMessage message) {
    List<AlertNotification.Item> items = message.items();
    int total = items.size() + message.omitted();
    boolean test = "test".equals(message.kind());
    List<Pdu> out = new ArrayList<>();
    if (items.isEmpty()) {
      out.add(pdu(s, message, null, total, test, message.title()));
      return out;
    }
    if (items.size() > MAX_PDUS) {
      out.add(pdu(s, message, items.get(0), total, test, message.title()));
      return out;
    }
    for (AlertNotification.Item item : items) {
      out.add(pdu(s, message, item, total, test, message.title()));
    }
    return out;
  }

  private static Pdu pdu(
      ChannelConfig.Snmp s,
      ChannelMessage message,
      AlertNotification.Item item,
      int total,
      boolean test,
      String title) {
    String base = s.baseOid();
    int notification;
    if (test) {
      notification = SnmpTrapOids.TEST;
    } else if (item != null && item.kind() == AlertNotification.Kind.RESOLVED) {
      notification = SnmpTrapOids.RESOLVED;
    } else {
      notification = SnmpTrapOids.FIRING;
    }
    Map<String, String> v = item == null ? Map.of() : item.variables();
    String severity = item == null ? message.severity() : item.severity().wire();
    int state =
        item == null
            ? SnmpTrapOids.STATE_FIRING
            : switch (item.kind()) {
              case RESOLVED -> SnmpTrapOids.STATE_RESOLVED;
              case RENOTIFY -> SnmpTrapOids.STATE_RENOTIFY;
              default -> SnmpTrapOids.STATE_FIRING;
            };
    Integer step = item != null && item.escalationStep() != null ? item.escalationStep() : null;
    if (step == null) {
      step = message.escalationStep();
    }
    String[] strings = {
      item == null ? "" : item.eventId().toString(),
      v.getOrDefault("app", message.appName() == null ? "" : message.appName()),
      v.getOrDefault("env", message.env() == null ? "" : message.env()),
      target(v),
      v.getOrDefault("rule", ""),
      v.getOrDefault("metric", ""),
      v.getOrDefault("value", ""),
      v.getOrDefault("threshold", ""),
      startedAt(v.get("started_at"), item == null ? null : item.at()),
      title == null ? "" : title,
      v.getOrDefault("link", message.link() == null ? "" : message.link()),
      labels(item == null ? message.labels() : item.labels())
    };
    for (int i = 0; i < strings.length; i++) {
      strings[i] = cut(clean(strings[i]), MAX_STRING_BYTES);
    }
    // Shrink to the PDU budget: the title, then the labels, then the link.
    int[] shrinkOrder = {9, 11, 10};
    for (int idx : shrinkOrder) {
      while (estimate(s, base, strings) > MAX_PDU_BYTES && !strings[idx].isEmpty()) {
        int bytes = strings[idx].getBytes(StandardCharsets.UTF_8).length;
        strings[idx] = cut(strings[idx], Math.max(0, bytes / 2 - 1));
      }
    }
    List<VarBind> vars = new ArrayList<>(16);
    vars.add(text(base, 1, strings[0]));
    vars.add(
        new VarBind(
            Oid.parse(SnmpTrapOids.object(base, 2)),
            SnmpValue.integer(
                "critical".equals(severity)
                    ? SnmpTrapOids.SEVERITY_CRITICAL
                    : SnmpTrapOids.SEVERITY_WARN)));
    vars.add(new VarBind(Oid.parse(SnmpTrapOids.object(base, 3)), SnmpValue.integer(state)));
    for (int i = 1; i <= 11; i++) {
      vars.add(text(base, i + 3, strings[i]));
    }
    vars.add(new VarBind(Oid.parse(SnmpTrapOids.object(base, 15)), SnmpValue.gauge32(total)));
    vars.add(
        new VarBind(
            Oid.parse(SnmpTrapOids.object(base, 16)), SnmpValue.gauge32(step == null ? 0 : step)));
    return new Pdu(Oid.parse(SnmpTrapOids.notification(base, notification)), vars);
  }

  private static VarBind text(String base, int arc, String value) {
    return new VarBind(
        Oid.parse(SnmpTrapOids.object(base, arc)),
        SnmpValue.octets(value.getBytes(StandardCharsets.UTF_8)));
  }

  /**
   * An estimate of the BER length of the whole message: the strings, 16 variable OIDs under the
   * base, the two standard variables and a header (v3: engine ID, user, 48-byte authentication and
   * privacy parameters, padding).
   */
  static int estimate(ChannelConfig.Snmp s, String base, String[] strings) {
    int oid = base.length() / 2 + 8;
    int total = 18 * (oid + 6);
    for (String str : strings) {
      total += str.getBytes(StandardCharsets.UTF_8).length;
    }
    total += 3 * 6; // integers and gauges
    int header =
        s.v3() ? 200 + (s.user() == null ? 0 : s.user().length()) : 40 + length(s.community());
    return total + header;
  }

  private static int length(String s) {
    return s == null ? 0 : s.length();
  }

  private static String target(Map<String, String> v) {
    for (String key : List.of("instance", "service", "host", "group")) {
      String value = v.get(key);
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return "";
  }

  /** {@code k=v;k=v}, sorted by key. */
  static String labels(Map<String, String> labels) {
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, String> e : new TreeMap<>(labels).entrySet()) {
      if (sb.length() > 0) {
        sb.append(';');
      }
      sb.append(e.getKey()).append('=').append(e.getValue());
    }
    return sb.toString();
  }

  /** The start as ISO-8601 with its offset; the item time in UTC when the variable is missing. */
  static String startedAt(String variable, Instant at) {
    if (variable != null) {
      try {
        return OffsetDateTime.parse(variable, STARTED_AT)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
      } catch (DateTimeParseException e) {
        // fall back to the item time
      }
    }
    return at == null ? "" : at.truncatedTo(ChronoUnit.SECONDS).toString();
  }

  /** C0 control characters and DEL removed (16 §8.8). */
  static String clean(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c >= 0x20 && c != 0x7f) {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  /**
   * The longest prefix of {@code s} whose UTF-8 is at most {@code max} bytes (whole characters).
   */
  static String cut(String s, int max) {
    byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= max) {
      return s;
    }
    int used = 0;
    int end = 0;
    while (end < s.length()) {
      int cp = s.codePointAt(end);
      int n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
      if (used + n > max) {
        break;
      }
      used += n;
      end += Character.charCount(cp);
    }
    return s.substring(0, end);
  }
}
