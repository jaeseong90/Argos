/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded;

import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.runner.TargetSource;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.integrations.IntegrationTargetRepository;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The runner's targets from PostgreSQL, passwords through the {@link TargetVault}. */
@Component
public class PostgresTargetSource implements TargetSource {

  private final IntegrationTargetRepository repository;
  private final TargetVault vault;
  private final Clock clock;

  public PostgresTargetSource(
      IntegrationTargetRepository repository, TargetVault vault, Clock clock) {
    this.repository = repository;
    this.vault = vault;
    this.clock = clock;
  }

  @Override
  public List<IntegrationTarget> targets() {
    return repository.list(TargetRules.MAX_TARGETS);
  }

  @Override
  public String password(IntegrationTarget target) throws CredentialUnavailableException {
    try {
      return vault.open(target.id(), target.passwordEnvelope());
    } catch (SecretUnavailableException e) {
      throw new CredentialUnavailableException(e.reason());
    }
  }

  @Override
  public void serverVersionSeen(UUID targetId, String version, String versionText) {
    repository.serverVersionSeen(targetId, version, versionText, clock.instant());
  }
}
