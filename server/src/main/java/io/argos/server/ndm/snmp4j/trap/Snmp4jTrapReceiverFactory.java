/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.ndm.snmp4j.Snmp4jLogging;
import io.argos.server.ndm.trap.TrapReceiver;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import org.springframework.stereotype.Component;

/** Opens SNMP4J trap listeners (docs/24 section 8; the only SNMP4J code of trap reception). */
@Component
public class Snmp4jTrapReceiverFactory implements TrapReceiver.Factory {

  private final Clock clock;

  public Snmp4jTrapReceiverFactory(Clock clock) {
    this.clock = clock;
  }

  @Override
  public TrapReceiver open(TrapReceiver.Config config, List<SnmpCredential> credentials)
      throws IOException {
    Snmp4jLogging.install();
    return new Snmp4jTrapReceiver(config, credentials, clock, System::nanoTime);
  }
}
