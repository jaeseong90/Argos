/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.config.ArgosProperties;
import io.argos.server.config.ServerBuild;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The channel implementations of this server ({@link WebhookChannel}, {@link SlackChannel}, {@link
 * EmailChannel}, and of ADR-0011 C-315 {@link TeamsChannel}, {@link TelegramChannel}, {@link
 * TemplatedWebhookChannel}, {@link SnmpTrapChannel}) with their shared HTTP and SMTP clients. Warns
 * at start when the SMTP settings relax TLS (16 §8.5, SEC-54).
 */
@Component
public class ChannelSenders {

  private static final Logger LOG = LoggerFactory.getLogger(ChannelSenders.class);

  private final Map<ChannelType, NotificationChannel> channels = new EnumMap<>(ChannelType.class);
  private final EmailChannel email;
  private final Supplier<TrapTransport> trapTransport;

  /**
   * The senders without an SNMP engine: SNMP trap deliveries fail with {@code snmp_unavailable}.
   */
  public ChannelSenders(
      ArgosProperties properties,
      DestinationValidator validator,
      ChannelTls tls,
      ServerBuild build,
      Clock clock) {
    this(properties, validator, tls, build, clock, (Supplier<TrapTransport>) () -> null);
  }

  /**
   * The senders.
   *
   * @param trapTransport the SNMP trap sender (the NDM SNMP4J adapter, C-317), if any
   */
  @Autowired
  public ChannelSenders(
      ArgosProperties properties,
      DestinationValidator validator,
      ChannelTls tls,
      ServerBuild build,
      Clock clock,
      ObjectProvider<TrapTransport> trapTransport) {
    this(
        properties,
        validator,
        tls,
        build,
        clock,
        (Supplier<TrapTransport>) trapTransport::getIfAvailable);
  }

  private ChannelSenders(
      ArgosProperties properties,
      DestinationValidator validator,
      ChannelTls tls,
      ServerBuild build,
      Clock clock,
      Supplier<TrapTransport> trapTransport) {
    this.trapTransport = trapTransport;
    Duration timeout = properties.alert().webhook().timeout();
    PinnedHttpClient http = new PinnedHttpClient(tls, timeout, "Argos/" + build.version());
    SmtpClient smtp =
        new SmtpClient(
            tls, tls.insecureContext(), HostResolver.system(DestinationValidator.DNS_TIMEOUT));
    this.email = new EmailChannel(properties.alert().smtp(), properties.web().publicUrl(), smtp);
    channels.put(ChannelType.WEBHOOK, new WebhookChannel(validator, http, clock));
    channels.put(ChannelType.SLACK, new SlackChannel(validator, http));
    channels.put(ChannelType.EMAIL, email);
    channels.put(ChannelType.TEAMS, new TeamsChannel(validator, http));
    channels.put(ChannelType.TELEGRAM, new TelegramChannel(validator, http));
    channels.put(
        ChannelType.TEMPLATED_WEBHOOK, new TemplatedWebhookChannel(validator, http, clock));
    channels.put(ChannelType.SNMP_TRAP, new SnmpTrapChannel(validator, trapTransport));
    ArgosProperties.Alert.Smtp s = properties.alert().smtp();
    if (s.insecure()) {
      LOG.warn(
          "argos.alert.smtp.insecure=true: alert mails may be sent without TLS and without"
              + " certificate verification (16 §8.5)");
    } else if (s.starttls() == ArgosProperties.Alert.Smtp.StartTls.OPTIONAL) {
      LOG.warn(
          "argos.alert.smtp.starttls=optional is ignored without argos.alert.smtp.insecure=true:"
              + " STARTTLS stays required");
    }
    if (!s.insecure() && !s.checkServerIdentity()) {
      LOG.warn(
          "argos.alert.smtp.check-server-identity=false: the SMTP certificate's host name is not"
              + " verified");
    }
  }

  /** The implementation of {@code type}. */
  public NotificationChannel of(ChannelType type) {
    return channels.get(type);
  }

  /**
   * This server's SNMP engine ID for the SNMP trap channel screen (lower-case hex), or null when
   * the SNMP engine is not available.
   */
  public String snmpLocalEngineId() {
    try {
      TrapTransport t = trapTransport.get();
      return t == null ? null : t.localEngineIdHex();
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** The e-mail channel (recipient domain checks at save). */
  public EmailChannel email() {
    return email;
  }
}
