/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import io.argos.server.auth.Sensitive;
import io.argos.server.auth.token.SecureTokens;
import io.argos.server.collector.api.TokenHash;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The shape of a host agent token (docs/27 section 3.3, ADR-0011 C-336, SEC-142): {@code argos_h_}
 * and 32 random bytes as 43 base64url characters, 51 characters in all. An agent token ({@code
 * argos_} + 43, 49 characters) never has this shape and a host token never has the agent token's,
 * so each intake refuses the other's tokens by their form alone. Stored as the SHA-256 hex of the
 * token ({@link TokenHash}, the rules of agent tokens) and shown by its prefix only.
 */
public final class HostTokens {

  /** The prefix of every host token. */
  public static final String PREFIX = "argos_h_";

  /** Characters of a host token. */
  public static final int LENGTH = PREFIX.length() + SecureTokens.TOKEN_LENGTH;

  /** Characters of the display prefix ({@code host_tokens.token_prefix CHAR(16)}). */
  public static final int DISPLAY_PREFIX_LENGTH = PREFIX.length() + 8;

  /** What a malformed value is shown as (never echoed). */
  public static final String MASKED = "argos_h_****";

  private static final Pattern FORMAT = Pattern.compile("argos_h_[A-Za-z0-9_-]{43}");

  private HostTokens() {}

  /** A new host token. */
  public static String generate() {
    String token = PREFIX + SecureTokens.newToken();
    if (!isWellFormed(token)) {
      throw new IllegalStateException("A generated host token does not have its shape");
    }
    return token;
  }

  /** Whether {@code token} has the host token shape; null has not. */
  public static boolean isWellFormed(@Sensitive @Nullable String token) {
    return token != null && token.length() == LENGTH && FORMAT.matcher(token).matches();
  }

  /** The lookup key of a well-formed token. */
  public static TokenHash hash(@Sensitive String token) {
    return TokenHash.of(token);
  }

  /** The display prefix of a well-formed token, {@value #MASKED} for anything else. */
  public static String displayPrefix(@Sensitive @Nullable String token) {
    return isWellFormed(token) ? token.substring(0, DISPLAY_PREFIX_LENGTH) : MASKED;
  }
}
