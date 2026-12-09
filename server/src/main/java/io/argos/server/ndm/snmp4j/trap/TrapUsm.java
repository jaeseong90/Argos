/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.ndm.snmp4j.TrapSupport;
import io.argos.server.ndm.trap.TrapLimits;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmUser;
import org.snmp4j.security.UsmUserEntry;
import org.snmp4j.security.UsmUserTable;
import org.snmp4j.smi.OctetString;

/**
 * The USM of the trap listener (docs/24 section 8.2, SEC-123): users are the v3 trap credentials,
 * looked up by user name; their keys are localized to the authoritative engine of each message (the
 * sender's engine for traps, Argos's for informs) from the Ku computed once per credential ({@link
 * TrapSupport}). Localized entries are kept for {@link TrapLimits#LOCALIZED_KEYS} user and engine
 * pairs (least recently used out), and at most {@link TrapLimits#LOCALIZATIONS_PER_SECOND} new
 * localizations for other engines are made per second: a sender cycling random engine IDs gets
 * {@code unknown user} answers (counted {@code auth_failed}) instead of CPU.
 */
// SNMP4J's USM is Serializable; the trap listener's USM is never serialized.
@SuppressWarnings("serial")
final class TrapUsm extends USM {

  private final OctetString local;
  private final TrapSupport keys;
  private final RateLimit localizations;
  private final Map<String, UsmUserEntry> cache;
  private volatile Map<OctetString, SnmpCredential> users = Map.of();
  private long generation;
  // The authoritative engine of the last user lookup: the message being processed (one receive
  // thread; the receiver clears it per datagram). SNMP4J keeps no state reference for traps.
  private volatile byte @Nullable [] lastEngine;

  TrapUsm(
      SecurityProtocols protocols,
      OctetString local,
      int boots,
      CounterSupport counters,
      TrapTimeTable times,
      TrapSupport keys,
      LongSupplier nanos) {
    super(protocols, local, boots, counters, new UsmUserTable(), times);
    this.local = local;
    this.keys = keys;
    this.localizations =
        new RateLimit(
            nanos, TrapLimits.LOCALIZATIONS_PER_SECOND, (int) TrapLimits.LOCALIZATIONS_PER_SECOND);
    this.cache = new Lru(TrapLimits.LOCALIZED_KEYS);
  }

  /** Replaces the users (v3 trap credentials by user name; the receiver owns the copies). */
  void users(Map<OctetString, SnmpCredential> next) {
    synchronized (cache) {
      users = Map.copyOf(next);
      generation++;
      cache.clear();
    }
  }

  /** The authoritative engine ID of the message being processed, or null. */
  byte @Nullable [] lastEngine() {
    return lastEngine;
  }

  /** Forgets the engine of the previous message. */
  void clearLastEngine() {
    lastEngine = null;
  }

  /** The credential of a user name, or null. */
  @Nullable SnmpCredential credential(OctetString userName) {
    return users.get(userName);
  }

  @Override
  public @Nullable UsmUserEntry getUser(
      OctetString engineID, OctetString securityName, UsmUser.LocalizationGrant grant) {
    lastEngine = engineID == null ? null : engineID.getValue();
    SnmpCredential c = users.get(securityName);
    if (c == null || engineID == null || engineID.length() == 0) {
      return null;
    }
    String key;
    synchronized (cache) {
      key = generation + ":" + c.id() + ":" + HexFormat.of().formatHex(engineID.getValue());
      UsmUserEntry hit = cache.get(key);
      if (hit != null) {
        return hit;
      }
    }
    if (!local.equals(engineID) && !localizations.tryTake()) {
      return null;
    }
    TrapSupport.Localized k;
    try {
      k = keys.localizedKeys(c, engineID.getValue());
    } catch (RuntimeException e) {
      return null;
    }
    UsmUserEntry entry =
        new UsmUserEntry(
            engineID.getValue(),
            new OctetString(securityName.getValue()),
            TrapSupport.authProtocol(c),
            k.auth(),
            TrapSupport.privProtocol(c),
            k.priv());
    synchronized (cache) {
      if (key.startsWith(generation + ":")) {
        cache.put(key, entry);
      }
    }
    return entry;
  }

  /** Localized entries cached now. */
  int cached() {
    synchronized (cache) {
      return cache.size();
    }
  }

  private static final class Lru extends LinkedHashMap<String, UsmUserEntry> {
    private static final long serialVersionUID = 1L;
    private final int max;

    Lru(int max) {
      super(256, 0.75f, true);
      this.max = max;
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<String, UsmUserEntry> eldest) {
      return size() > max;
    }
  }
}
