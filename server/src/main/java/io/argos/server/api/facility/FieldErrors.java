/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.facility.FacilityRules;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Field errors of one request: the first reason per field, 400 {@code invalid_request}. */
final class FieldErrors {

  private final Map<String, String> byField = new LinkedHashMap<>();

  void add(String field, String reason) {
    if (byField.size() < 100) {
      byField.putIfAbsent(field, reason);
    }
  }

  boolean has(String field) {
    return byField.containsKey(field);
  }

  boolean any() {
    return !byField.isEmpty();
  }

  void throwIfAny() {
    if (byField.isEmpty()) {
      return;
    }
    ApiException ex = new ApiException(ErrorCode.INVALID_REQUEST);
    byField.forEach(ex::detail);
    throw ex;
  }

  /** A required name of 1 to {@code max} characters without control characters. */
  String name(@Nullable String value, String field, int max) {
    if (value == null) {
      add(field, "required");
      return "";
    }
    String s = value.strip();
    if (s.isEmpty() || s.length() > max) {
      add(field, "length");
    } else if (FacilityRules.control(s, false)) {
      add(field, "control_character");
    }
    return s;
  }

  /** An optional text of at most {@code max} characters (null when blank). */
  @Nullable String text(@Nullable String value, String field, int max, boolean multiline) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String s = value.strip();
    if (s.length() > max) {
      add(field, "length");
    } else if (FacilityRules.control(s, multiline)) {
      add(field, "control_character");
    }
    return s;
  }

  /** A required integer of {@code min} to {@code max}. */
  int integer(@Nullable Integer value, String field, int min, int max) {
    if (value == null) {
      add(field, "required");
      return min;
    }
    if (value < min || value > max) {
      add(field, "out_of_range");
    }
    return value;
  }

  /** An optional integer of {@code min} to {@code max}, or {@code fallback}. */
  int integer(@Nullable Integer value, String field, int min, int max, int fallback) {
    return value == null ? fallback : integer(value, field, min, max);
  }

  /** An optional value of {@code allowed}, or {@code fallback}. */
  String choice(
      @Nullable String value, String field, Set<String> allowed, @Nullable String fallback) {
    if (value == null || value.isBlank()) {
      if (fallback == null) {
        add(field, "required");
        return "";
      }
      return fallback;
    }
    if (!allowed.contains(value)) {
      add(field, "invalid");
    }
    return value;
  }
}
