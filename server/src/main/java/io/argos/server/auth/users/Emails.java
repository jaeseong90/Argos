/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.users;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The e-mail address of a user (ADR-0010 C-284 (4)): optional, at most {@value #MAX_LENGTH}
 * characters, checked for its form only (no confirmation mail). Personal data: the value never goes
 * to logs, exceptions or audit details (02 classification).
 */
public final class Emails {

  /** Characters at most (RFC 5321 path limit, {@code users.email}). */
  public static final int MAX_LENGTH = 254;

  /** Characters of the local part at most (RFC 5321). */
  static final int MAX_LOCAL = 64;

  /**
   * {@code local@domain}: the local part of RFC 5322 {@code dot-atom} characters, the domain of
   * letters, digits and hyphens in at least two dot-separated labels (an internationalised domain
   * is written in its ASCII form).
   */
  private static final Pattern FORM =
      Pattern.compile(
          "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*"
              + "@[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
              + "(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+");

  private Emails() {}

  /**
   * The stored form of a requested address: stripped; empty clears it (null).
   *
   * @param raw the requested value; null and blank clear the address
   * @param field the request field for the error detail
   * @throws ApiException 400 {@code invalid_request} ({@code <field>: invalid}) for anything that
   *     is not an address of the accepted form
   */
  public static @Nullable String normalize(@Nullable String raw, String field) {
    if (raw == null) {
      return null;
    }
    String value = raw.strip();
    if (value.isEmpty()) {
      return null;
    }
    int at = value.indexOf('@');
    if (value.length() > MAX_LENGTH || at < 1 || at > MAX_LOCAL || !FORM.matcher(value).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The e-mail address is invalid")
          .detail(field, "invalid");
    }
    return value;
  }
}
