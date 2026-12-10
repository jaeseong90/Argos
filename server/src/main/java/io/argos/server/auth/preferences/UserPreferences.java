/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.preferences;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A user's alert sound and desktop notification settings (JENNIFER P0 (3), ADR-0011 C-313, C-314;
 * 14 §4.1 {@code GET·PUT /auth/me/preferences}, 15 §9.9a, 16 §8.9). The server only stores them:
 * the browser decides every sound and notification from the WebSocket {@code alert} push and these
 * values (12 §5.14.3).
 *
 * <p>Keys and ranges (the allow list of 16 §8.9; nothing else is ever stored):
 *
 * <ul>
 *   <li>{@code alert_sound.enabled}: boolean, default false
 *   <li>{@code alert_sound.min_severity}: {@code warn} or {@code critical}, default {@code
 *       critical}
 *   <li>{@code alert_sound.repeat_s}: 0, 30, 60 or 300 (0: no repeat), default 60
 *   <li>{@code alert_sound.volume}: integer 0 to 100, default 70
 *   <li>{@code alert_sound.resolved_chime}: boolean, default false
 *   <li>{@code desktop_notify.enabled}: boolean, default false
 *   <li>{@code desktop_notify.min_severity}: {@code warn} or {@code critical}, default {@code
 *       critical}
 *   <li>{@code alert_scope}: {@code all_visible} or {@code my_teams}, default {@code all_visible}
 *   <li>{@code network_device_views}: the saved views of the network device list (docs/26 3.1.2,
 *       ADR-0011 C-325): at most {@value #MAX_VIEWS} objects {@code {"name", "query"}}, a name of 1
 *       to {@value #MAX_VIEW_NAME} characters (unique, no control characters) and the list's URL
 *       query of at most {@value #MAX_VIEW_QUERY} characters; a request replaces the whole list;
 *       default empty
 * </ul>
 *
 * @param alertSound the sound settings
 * @param desktopNotify the desktop notification settings
 * @param alertScope {@code all_visible} or {@code my_teams}
 * @param networkDeviceViews the saved views of the network device list
 */
public record UserPreferences(
    AlertSound alertSound,
    DesktopNotify desktopNotify,
    String alertScope,
    List<SavedView> networkDeviceViews) {

  public UserPreferences {
    networkDeviceViews = List.copyOf(networkDeviceViews);
  }

  /** Saved views of a list at most. */
  public static final int MAX_VIEWS = 10;

  /** Longest saved view name, characters. */
  public static final int MAX_VIEW_NAME = 40;

  /** Longest saved view query, characters. */
  public static final int MAX_VIEW_QUERY = 300;

  /**
   * A saved view of a list: a name and the list's URL query (filters, sort, grouping).
   *
   * @param name the name the user gave it
   * @param query the URL query without the leading {@code ?}
   */
  public record SavedView(String name, String query) {}

  /** Largest request body and stored object, in bytes (14 §4.1, 13 §3.9). */
  public static final int MAX_BYTES = 4096;

  /** The severities a minimum may name. */
  public static final Set<String> SEVERITIES = Set.of("warn", "critical");

  /** The repeat intervals of an unacknowledged critical alert, seconds (0: no repeat; C-314). */
  public static final Set<Integer> REPEATS = Set.of(0, 30, 60, 300);

  /** The scopes of the alerts that sound or notify. */
  public static final Set<String> SCOPES = Set.of("all_visible", "my_teams");

  /** Top-level keys of a request ({@code updated_at} is read-only: accepted and ignored). */
  static final Set<String> TOP_KEYS =
      Set.of("alert_sound", "desktop_notify", "alert_scope", "network_device_views");

  static final Set<String> SOUND_KEYS =
      Set.of("enabled", "min_severity", "repeat_s", "volume", "resolved_chime");

  static final Set<String> DESKTOP_KEYS = Set.of("enabled", "min_severity");

  /** The read-only top-level key of the response that a request may echo. */
  static final String UPDATED_AT = "updated_at";

  /**
   * The sound settings.
   *
   * @param enabled whether alerts sound
   * @param minSeverity the lowest severity that sounds
   * @param repeatS seconds between repeats of an unacknowledged critical alert, 0: none
   * @param volume 0 to 100
   * @param resolvedChime whether a RESOLVED alert chimes
   */
  public record AlertSound(
      boolean enabled, String minSeverity, int repeatS, int volume, boolean resolvedChime) {}

  /**
   * The desktop notification settings.
   *
   * @param enabled whether alerts show a desktop notification (the browser's permission aside)
   * @param minSeverity the lowest severity that notifies
   */
  public record DesktopNotify(boolean enabled, String minSeverity) {}

  /** The settings of a user that never saved any (14 §4.1). */
  public static final UserPreferences DEFAULTS =
      new UserPreferences(
          new AlertSound(false, "critical", 60, 70, false),
          new DesktopNotify(false, "critical"),
          "all_visible",
          List.of());

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** The settings as the stored JSON object (every key written). */
  public String toJson() {
    ObjectNode root = JSON.createObjectNode();
    ObjectNode sound = root.putObject("alert_sound");
    sound.put("enabled", alertSound.enabled());
    sound.put("min_severity", alertSound.minSeverity());
    sound.put("repeat_s", alertSound.repeatS());
    sound.put("volume", alertSound.volume());
    sound.put("resolved_chime", alertSound.resolvedChime());
    ObjectNode desktop = root.putObject("desktop_notify");
    desktop.put("enabled", desktopNotify.enabled());
    desktop.put("min_severity", desktopNotify.minSeverity());
    root.put("alert_scope", alertScope);
    ArrayNode views = root.putArray("network_device_views");
    for (SavedView v : networkDeviceViews) {
      views.addObject().put("name", v.name()).put("query", v.query());
    }
    return JSON.writeValueAsString(root);
  }

  /**
   * The settings of a stored object: every known key with a valid value is taken, anything else (an
   * unknown key, a value out of range, unreadable text) keeps the default. The server writes only
   * checked objects, so this matters only for rows of a later version or edited by hand.
   */
  public static UserPreferences fromStored(String json) {
    if (json == null) {
      return DEFAULTS;
    }
    JsonNode root;
    try {
      root = JSON.readTree(json);
    } catch (JacksonException e) {
      return DEFAULTS;
    }
    if (root == null || !root.isObject()) {
      return DEFAULTS;
    }
    Merge merge = new Merge(DEFAULTS, false);
    merge.apply(root);
    return merge.result();
  }

  /**
   * Applies a {@code PUT /auth/me/preferences} body: the keys it names replace the stored values,
   * the others stay (14 §4.1).
   *
   * @throws ApiException 400 {@code invalid_request} with one detail per refused field: {@code
   *     <key>: unknown_field}, {@code not_an_object}, {@code not_a_boolean}, {@code invalid} (not
   *     one of the allowed values) or {@code out_of_range} (volume)
   */
  public UserPreferences apply(JsonNode body) {
    if (body == null || !body.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
    Merge merge = new Merge(this, true);
    merge.apply(body);
    if (!merge.errors.isEmpty()) {
      ApiException e = new ApiException(ErrorCode.INVALID_REQUEST, "The preferences are invalid");
      for (String[] d : merge.errors) {
        e.detail(d[0], d[1]);
      }
      throw e;
    }
    return merge.result();
  }

  /** One merge of an object into settings; strict merges collect errors, lenient ones skip. */
  private static final class Merge {

    private final boolean strict;
    private final List<String[]> errors = new ArrayList<>();
    private boolean soundEnabled;
    private String soundMin;
    private int repeat;
    private int volume;
    private boolean chime;
    private boolean desktopEnabled;
    private String desktopMin;
    private String scope;
    private List<SavedView> views;

    Merge(UserPreferences base, boolean strict) {
      this.strict = strict;
      this.soundEnabled = base.alertSound.enabled();
      this.soundMin = base.alertSound.minSeverity();
      this.repeat = base.alertSound.repeatS();
      this.volume = base.alertSound.volume();
      this.chime = base.alertSound.resolvedChime();
      this.desktopEnabled = base.desktopNotify.enabled();
      this.desktopMin = base.desktopNotify.minSeverity();
      this.scope = base.alertScope;
      this.views = base.networkDeviceViews;
    }

    UserPreferences result() {
      return new UserPreferences(
          new AlertSound(soundEnabled, soundMin, repeat, volume, chime),
          new DesktopNotify(desktopEnabled, desktopMin),
          scope,
          views);
    }

    private void error(String field, String reason) {
      if (strict) {
        errors.add(new String[] {field, reason});
      }
    }

    void apply(JsonNode root) {
      for (String key : root.propertyNames()) {
        JsonNode v = root.get(key);
        switch (key) {
          case "alert_sound" -> sound(v);
          case "desktop_notify" -> desktop(v);
          case "alert_scope" -> {
            String s = choice(v, SCOPES, key);
            if (s != null) {
              scope = s;
            }
          }
          case "network_device_views" -> views(v);
          case UPDATED_AT -> {
            // Read-only: a client may send back the object it read.
          }
          default -> error(key, "unknown_field");
        }
      }
    }

    private void sound(JsonNode v) {
      if (v == null || !v.isObject()) {
        error("alert_sound", "not_an_object");
        return;
      }
      for (String key : v.propertyNames()) {
        JsonNode f = v.get(key);
        String field = "alert_sound." + key;
        switch (key) {
          case "enabled" -> {
            Boolean b = bool(f, field);
            if (b != null) {
              soundEnabled = b;
            }
          }
          case "min_severity" -> {
            String s = choice(f, SEVERITIES, field);
            if (s != null) {
              soundMin = s;
            }
          }
          case "repeat_s" -> {
            if (f != null && f.isIntegralNumber() && REPEATS.contains(f.asInt())) {
              repeat = f.asInt();
            } else {
              error(field, "invalid");
            }
          }
          case "volume" -> {
            if (f == null || !f.isIntegralNumber()) {
              error(field, "invalid");
            } else if (f.asLong() < 0 || f.asLong() > 100) {
              error(field, "out_of_range");
            } else {
              volume = f.asInt();
            }
          }
          case "resolved_chime" -> {
            Boolean b = bool(f, field);
            if (b != null) {
              chime = b;
            }
          }
          default -> error(field, "unknown_field");
        }
      }
    }

    private void desktop(JsonNode v) {
      if (v == null || !v.isObject()) {
        error("desktop_notify", "not_an_object");
        return;
      }
      for (String key : v.propertyNames()) {
        JsonNode f = v.get(key);
        String field = "desktop_notify." + key;
        switch (key) {
          case "enabled" -> {
            Boolean b = bool(f, field);
            if (b != null) {
              desktopEnabled = b;
            }
          }
          case "min_severity" -> {
            String s = choice(f, SEVERITIES, field);
            if (s != null) {
              desktopMin = s;
            }
          }
          default -> error(field, "unknown_field");
        }
      }
    }

    private void views(JsonNode v) {
      String field = "network_device_views";
      if (v == null || !v.isArray()) {
        error(field, "not_an_array");
        return;
      }
      if (v.size() > MAX_VIEWS) {
        error(field, "too_many");
        return;
      }
      List<SavedView> out = new ArrayList<>();
      Set<String> names = new HashSet<>();
      int i = 0;
      for (JsonNode item : v) {
        String at = field + "[" + i++ + "]";
        if (item == null || !item.isObject()) {
          error(at, "not_an_object");
          return;
        }
        for (String key : item.propertyNames()) {
          if (!key.equals("name") && !key.equals("query")) {
            error(at + "." + key, "unknown_field");
            return;
          }
        }
        JsonNode name = item.get("name");
        JsonNode query = item.get("query");
        if (name == null || !name.isString()) {
          error(at + ".name", "invalid");
          return;
        }
        String n = name.asString().strip();
        if (n.isEmpty() || n.length() > MAX_VIEW_NAME || hasControl(n)) {
          error(at + ".name", "invalid");
          return;
        }
        if (!names.add(n)) {
          error(at + ".name", "duplicate");
          return;
        }
        if (query == null || !query.isString()) {
          error(at + ".query", "invalid");
          return;
        }
        String q = query.asString();
        if (q.startsWith("?")) {
          q = q.substring(1);
        }
        if (q.length() > MAX_VIEW_QUERY || hasControl(q)) {
          error(at + ".query", "invalid");
          return;
        }
        out.add(new SavedView(n, q));
      }
      views = out;
    }

    private static boolean hasControl(String s) {
      for (int k = 0; k < s.length(); k++) {
        if (Character.isISOControl(s.charAt(k))) {
          return true;
        }
      }
      return false;
    }

    private Boolean bool(JsonNode f, String field) {
      if (f != null && f.isBoolean()) {
        return f.asBoolean();
      }
      error(field, "not_a_boolean");
      return null;
    }

    private String choice(JsonNode f, Set<String> allowed, String field) {
      if (f != null && f.isString() && allowed.contains(f.asString())) {
        return f.asString();
      }
      error(field, "invalid");
      return null;
    }
  }
}
