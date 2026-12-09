/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.ingest.ServerMasking;
import io.argos.server.storage.postgres.ndm.NdmSettingsRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Privacy modes of collected device strings (docs/24 section 14, SEC-124): applied before anything
 * is stored. Settings key {@code ndm.privacy}: {@code {"sys_contact": "off|masked|plain",
 * "sys_location": "masked|plain|off", "if_alias": "masked|plain", "trap_varbinds":
 * "masked|plain"}}; missing keys take the defaults (sysContact off, the others masked). The trap
 * settings API (NDM-TRAP) writes the key; the value is read at most every 30 seconds.
 */
@Component
public class NdmPrivacy {

  /** A mode. */
  public enum Mode {
    /** Not collected (the stored value is removed at the next inventory). */
    OFF,
    /** Personal data patterns (email, phone, resident number, card, token) masked. */
    MASKED,
    /** Stored as collected. */
    PLAIN;

    static Mode of(@Nullable String s, Mode dflt) {
      if (s == null) {
        return dflt;
      }
      return switch (s.toLowerCase(Locale.ROOT)) {
        case "off" -> OFF;
        case "masked" -> MASKED;
        case "plain" -> PLAIN;
        default -> dflt;
      };
    }

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * The modes.
   *
   * @param sysContact sysContact (default off)
   * @param sysLocation sysLocation (default masked)
   * @param ifAlias ifAlias and LLDP/CDP remote port descriptions (default masked; never off)
   * @param trapVarbinds trap varbind values (default masked; never off)
   */
  public record Modes(Mode sysContact, Mode sysLocation, Mode ifAlias, Mode trapVarbinds) {

    /** The defaults of docs/24 section 14. */
    public static final Modes DEFAULT = new Modes(Mode.OFF, Mode.MASKED, Mode.MASKED, Mode.MASKED);
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration CACHE = Duration.ofSeconds(30);

  private final NdmSettingsRepository settings;
  private final Clock clock;
  private volatile Modes cached = Modes.DEFAULT;
  private volatile Instant readAt = Instant.MIN;

  public NdmPrivacy(NdmSettingsRepository settings, Clock clock) {
    this.settings = settings;
    this.clock = clock;
  }

  /** The current modes (defaults when the setting is missing or unreadable). */
  public Modes modes() {
    Instant now = clock.instant();
    if (now.isBefore(readAt.plus(CACHE))) {
      return cached;
    }
    Modes m = Modes.DEFAULT;
    try {
      String json = settings.get(NdmSettingsRepository.PRIVACY).orElse(null);
      if (json != null) {
        JsonNode n = JSON.readTree(json);
        m =
            new Modes(
                Mode.of(text(n, "sys_contact"), Mode.OFF),
                Mode.of(text(n, "sys_location"), Mode.MASKED),
                noOff(Mode.of(text(n, "if_alias"), Mode.MASKED)),
                noOff(Mode.of(text(n, "trap_varbinds"), Mode.MASKED)));
      }
    } catch (RuntimeException e) {
      m = Modes.DEFAULT;
    }
    cached = m;
    readAt = now;
    return m;
  }

  /** Forgets the cached modes (the settings changed). */
  public void invalidate() {
    readAt = Instant.MIN;
  }

  /** {@code text} under {@code mode}: null for off, masked or as is. */
  public static @Nullable String apply(Mode mode, @Nullable String text) {
    if (text == null) {
      return null;
    }
    return switch (mode) {
      case OFF -> null;
      case MASKED -> ServerMasking.mask(text, false);
      case PLAIN -> text;
    };
  }

  private static Mode noOff(Mode m) {
    return m == Mode.OFF ? Mode.MASKED : m;
  }

  private static @Nullable String text(JsonNode n, String key) {
    JsonNode v = n.get(key);
    return v == null || v.isNull() ? null : v.asString();
  }
}
