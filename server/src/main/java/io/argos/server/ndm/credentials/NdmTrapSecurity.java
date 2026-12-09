/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.credentials;

import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.TrapSecurity;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.ndm.NdmSettingsRepository;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link TrapSecurity} for the trap listener (docs/24 section 8.2): the trap credentials, decrypted
 * on each call, and Argos's SNMP engine ID ({@code ndm.engine_id}), created once: RFC 3411 format 5
 * (octets) under the enterprise number of the documentation PEN 32473 until the project has its own
 * (ADR-0011 C-308 PJ-1), followed by 16 random bytes.
 */
@Component
public class NdmTrapSecurity implements TrapSecurity {

  private static final Logger LOG = LoggerFactory.getLogger(NdmTrapSecurity.class);

  /** {@code 0x80000000 | 32473} and format 5. */
  static final String ENGINE_PREFIX = "80007ed905";

  private static final Pattern HEX = Pattern.compile("[0-9a-f]{10,64}");

  private final CredentialService credentials;
  private final NdmSettingsRepository settings;
  private final SecureRandom random = new SecureRandom();
  private volatile String engineId;

  public NdmTrapSecurity(CredentialService credentials, NdmSettingsRepository settings) {
    this.credentials = credentials;
    this.settings = settings;
  }

  @Override
  public List<SnmpCredential> trapCredentials() {
    List<SnmpCredential> out = new ArrayList<>();
    for (StoredCredential c : credentials.all()) {
      if (!c.usageTrap()) {
        continue;
      }
      try {
        out.add(credentials.open(c));
      } catch (SecretUnavailableException e) {
        LOG.warn("An SNMP trap credential cannot be decrypted (secret_unavailable); it is skipped");
      }
    }
    return out;
  }

  @Override
  public String localEngineIdHex() {
    String e = engineId;
    if (e != null) {
      return e;
    }
    synchronized (this) {
      if (engineId == null) {
        byte[] r = new byte[16];
        random.nextBytes(r);
        String fresh = ENGINE_PREFIX + HexFormat.of().formatHex(r);
        String stored = settings.putIfAbsent(NdmSettingsRepository.ENGINE_ID, "\"" + fresh + "\"");
        String hex = stored.replace("\"", "").strip();
        engineId = HEX.matcher(hex).matches() ? hex : fresh;
      }
      return engineId;
    }
  }

  @Override
  public long generation() {
    return credentials.generation();
  }
}
