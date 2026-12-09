/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.notify;

import io.argos.server.storage.postgres.alert.channel.SnmpEngineBootsRepository;
import org.springframework.stereotype.Component;

/**
 * This server's SNMP engine boots and time (RFC 3414 §2.2.2; 12 §5.14.2, ADR-0011 C-317): the first
 * use in a process increases {@code settings snmp.engine_boots} by one and stores it before any
 * SNMPv3 message leaves, and the engine time counts the seconds since that moment. The SNMP trap
 * channel ({@link TrapSender}) and the inform responses of the trap listener use this one bean, so
 * that the one engine ID ({@code ndm.engine_id}) has one boots and time.
 */
@Component
public class EngineBoots {

  private final SnmpEngineBootsRepository repository;
  private volatile long boots = -1;
  private volatile long bootNanos;

  public EngineBoots(SnmpEngineBootsRepository repository) {
    this.repository = repository;
  }

  /** snmpEngineBoots of this start (increased and stored on the first call). */
  public int boots() {
    long b = boots;
    if (b < 0) {
      synchronized (this) {
        if (boots < 0) {
          long stored = repository.increment();
          bootNanos = System.nanoTime();
          boots = Math.max(1, Math.min(SnmpEngineBootsRepository.MAX, stored));
        }
        b = boots;
      }
    }
    return (int) b;
  }

  /** snmpEngineTime: seconds since this start's boots were stored (0 before). */
  public int engineTimeSeconds() {
    if (boots < 0) {
      return 0;
    }
    long seconds = (System.nanoTime() - bootNanos) / 1_000_000_000L;
    return (int) Math.min(SnmpEngineBootsRepository.MAX, Math.max(0, seconds));
  }

  /** sysUpTime of the notifications: hundredths of a second since the boots were stored. */
  public long upTimeHundredths() {
    if (boots < 0) {
      return 0;
    }
    return Math.max(0, (System.nanoTime() - bootNanos) / 10_000_000L) & 0xFFFF_FFFFL;
  }
}
