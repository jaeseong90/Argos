/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The database links of metric query alerts (ADR-0011 C-323). */
@Tag("req:C-323")
class DeepLinksDatabaseTest {

  private static final Instant AT = Instant.parse("2026-12-09T10:00:00.700Z");
  private static final UUID EVENT = UUID.fromString("7c2b9a63-6b0e-4d5c-9f5b-0d7f3a1d2e4f");

  @Test
  @DisplayName(
      "T-SV-424 a metric query alert grouped by db_entity links to the database screen, by"
          + " query_signature too to the query screen, ±15 minutes around the firing with the"
          + " event highlighted; a group without a valid unsigned decimal entity or signature"
          + " has no database link")
  void databaseLinks() {
    String q =
        DeepLinks.database(
            "https://argos.example.com/",
            Map.of("db_entity", "18446744073709551615", "query_signature", "42"),
            AT,
            EVENT);
    assertThat(q)
        .isEqualTo(
            "https://argos.example.com/databases/18446744073709551615/queries/42"
                + "?from=2026-12-09T09%3A45%3A00Z&to=2026-12-09T10%3A15%3A00Z&alert="
                + EVENT);
    assertThat(DeepLinks.database(null, Map.of("db_entity", "77", "kind", "x"), AT, EVENT))
        .startsWith("/databases/77?from=")
        .endsWith("&alert=" + EVENT);
    assertThat(
            DeepLinks.database(null, Map.of("db_entity", "77", "query_signature", ""), AT, EVENT))
        .startsWith("/databases/77?");
    assertThat(DeepLinks.database(null, Map.of("db_instance", "db:5432"), AT, EVENT)).isNull();
    assertThat(DeepLinks.database(null, Map.of("db_entity", "-1"), AT, EVENT)).isNull();
    assertThat(DeepLinks.database(null, Map.of("db_entity", "18446744073709551616"), AT, EVENT))
        .isNull();
    assertThat(
            DeepLinks.database(
                null, Map.of("db_entity", "77", "query_signature", "../admin"), AT, EVENT))
        .isNull();
  }
}
