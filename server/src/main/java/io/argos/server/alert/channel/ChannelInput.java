/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.util.List;

/**
 * The type-specific fields of {@code POST} and {@code PUT /alerts/channels} (14 §4.13, 12 §5.14.2).
 * On a change, a null field keeps the stored value; secrets (URL, bot token, community,
 * passphrases, secret header values) are re-entered or kept, never shown. {@link #toString()} names
 * no value.
 *
 * @param target the URL (webhook, Slack, Teams, templated webhook) or the recipients (e-mail)
 * @param secret a webhook signing secret, or a Telegram bot token
 * @param allowHttp ask for a plain http URL (Telegram: the API address)
 * @param chatId Telegram chat id
 * @param apiBase Telegram Bot API server
 * @param silentWarn Telegram: warnings without a sound
 * @param host SNMP receiver host
 * @param port SNMP receiver port
 * @param version SNMP {@code v2c} or {@code v3}
 * @param pdu SNMP {@code trap} or {@code inform}
 * @param community SNMPv2c community
 * @param user SNMPv3 user
 * @param securityLevel SNMPv3 {@code authPriv} or {@code authNoPriv}
 * @param authProtocol SNMPv3 authentication protocol
 * @param authPassphrase SNMPv3 authentication passphrase
 * @param privProtocol SNMPv3 privacy protocol
 * @param privPassphrase SNMPv3 privacy passphrase
 * @param contextName SNMPv3 context name
 * @param baseOid SNMP enterprise OID of the notifications
 * @param method templated webhook {@code POST} or {@code PUT}
 * @param contentType templated webhook {@code json}, {@code form} or {@code text}
 * @param headers templated webhook headers (the whole list; a secret header without a value keeps
 *     its stored value)
 * @param bodyTemplate templated webhook body template
 * @param perItem templated webhook: one request per item
 * @param successMatch templated webhook: literal the response must contain (empty: none)
 * @param sign templated webhook: add {@code X-Argos-Signature}
 */
public record ChannelInput(
    String target,
    String secret,
    Boolean allowHttp,
    String chatId,
    String apiBase,
    Boolean silentWarn,
    String host,
    Integer port,
    String version,
    String pdu,
    String community,
    String user,
    String securityLevel,
    String authProtocol,
    String authPassphrase,
    String privProtocol,
    String privPassphrase,
    String contextName,
    String baseOid,
    String method,
    String contentType,
    List<HeaderInput> headers,
    String bodyTemplate,
    Boolean perItem,
    String successMatch,
    Boolean sign) {

  /**
   * One header of a templated webhook.
   *
   * @param name the header name
   * @param value the value; null for a secret header keeps the stored value of the same name
   * @param secret whether the value is a secret
   */
  public record HeaderInput(String name, String value, Boolean secret) {

    @Override
    public String toString() {
      return "HeaderInput[" + name + "]";
    }
  }

  /** The fields of the three WO-25 types only. */
  public static ChannelInput basic(String target, String secret, Boolean allowHttp) {
    return new ChannelInput(
        target, secret, allowHttp, null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null, null, null);
  }

  /** Whether any field of the types of C-315 besides target, secret and allow_http is set. */
  public boolean hasTypeFields() {
    return chatId != null
        || apiBase != null
        || silentWarn != null
        || host != null
        || port != null
        || version != null
        || pdu != null
        || community != null
        || user != null
        || securityLevel != null
        || authProtocol != null
        || authPassphrase != null
        || privProtocol != null
        || privPassphrase != null
        || contextName != null
        || baseOid != null
        || method != null
        || contentType != null
        || headers != null
        || bodyTemplate != null
        || perItem != null
        || successMatch != null
        || sign != null;
  }

  @Override
  public String toString() {
    return "ChannelInput[****]";
  }
}
