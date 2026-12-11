/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.ui;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.storage.postgres.ui.UiMenuRepository;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The menu display setting (14 §4.30, ADR-0011 C-332 (1)): an administrator hides areas and menu
 * screens that the organisation does not use, and the server lists the screens the menu marks
 * "Beta". Hiding changes the side menu only: every route still opens for whoever may open it, and
 * no permission follows from the setting (SEC-139). The overview and administration areas, the live
 * console, the overview and the administration screens cannot be hidden, so that no administrator
 * can lock the way back out of the menu.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class UiMenuController {

  /** Entries of one list at most. */
  public static final int MAX_ENTRIES = 100;

  /** The id format of areas and screens. */
  static final Pattern ID = Pattern.compile("^[a-z][a-z0-9-]{0,63}$");

  /** Areas that cannot be hidden. */
  static final Set<String> FIXED_AREAS = Set.of("overview", "admin");

  /** Screens that cannot be hidden (and every {@code admin-*} screen). */
  static final Set<String> FIXED_SCREENS = Set.of("live", "overview");

  /**
   * The screens the menu marks "Beta" (C-332 (1)): every screen of the infrastructure (network)
   * area and the SLO screens. The ids are those of the UI's screen registry ({@code
   * ui/src/routes/screens.ts}).
   */
  public static final List<String> BETA_SCREENS =
      List.of(
          "network",
          "network-devices",
          "network-interfaces",
          "network-device",
          "network-interface",
          "network-traps",
          "network-profiles",
          "network-topology",
          "network-topology-map",
          "network-events",
          "network-facility",
          "network-facility-room",
          "network-facility-rack",
          "network-performance",
          "slos",
          "slo");

  private static final Logger LOG = LoggerFactory.getLogger(UiMenuController.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Target SETTING = new Target("setting", UiMenuRepository.KEY, "Menu display");

  private final UiMenuRepository repository;
  private final AuditService audit;

  public UiMenuController(UiMenuRepository repository, AuditService audit) {
    this.repository = repository;
    this.audit = audit;
  }

  /** The menu display setting, for every signed-in user. */
  @GetMapping("/api/v1/ui/menu")
  @Operation(
      operationId = "ui_menu_get",
      summary = "The menu display setting",
      description =
          "Areas and screens an administrator hid from the side menu, and the screens the menu"
              + " marks Beta. Display only: a hidden screen still opens for whoever may open it.")
  public Envelope<UiMenuDtos.UiMenu> menu() {
    Stored s = stored();
    return Envelope.of(new UiMenuDtos.UiMenu(s.areas(), s.screens(), BETA_SCREENS));
  }

  /** Replaces the menu display setting. */
  @PutMapping("/api/v1/admin/ui/menu")
  @RequiresRole(Role.ADMIN)
  @ArgosAudit(AuditEvent.UI_MENU_CHANGED)
  @Operation(
      operationId = "ui_menu_update",
      summary = "Change the menu display setting",
      description =
          "Replaces both lists. Ids match ^[a-z][a-z0-9-]{0,63}$, at most 100 per list, duplicates"
              + " are kept once. The areas overview and admin and the screens live, overview and"
              + " admin-* cannot be hidden (400 not_hideable). Unknown ids are kept (a newer UI may"
              + " know them). Hiding is not a permission.")
  public Envelope<UiMenuDtos.UiMenu> update(
      @RequestBody(required = false) UiMenuDtos.@Nullable UiMenuUpdateRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    List<String> areas = ids("hidden_areas", body.hiddenAreas(), true);
    List<String> screens = ids("hidden_screens", body.hiddenScreens(), false);
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    Stored before = stored();
    ObjectNode n = JSON.createObjectNode();
    areas.forEach(n.putArray("hidden_areas")::add);
    screens.forEach(n.putArray("hidden_screens")::add);
    repository.put(n.toString(), principal.userId());
    audit.record(
        AuditEvent.UI_MENU_CHANGED,
        Actor.user(principal, request),
        SETTING,
        AuditResult.success(),
        fields(before.areas(), before.screens()),
        fields(areas, screens));
    return Envelope.of(new UiMenuDtos.UiMenu(areas, screens, BETA_SCREENS));
  }

  /** Whether a screen may be hidden. */
  static boolean screenHideable(String id) {
    return !FIXED_SCREENS.contains(id) && !id.startsWith("admin-") && !id.equals("admin");
  }

  private static List<String> ids(String field, @Nullable List<String> values, boolean areas) {
    if (values == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "required");
    }
    if (values.size() > MAX_ENTRIES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail(field, "too_many_values");
    }
    Set<String> out = new LinkedHashSet<>();
    for (String v : values) {
      if (v == null || !ID.matcher(v).matches()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid_value");
      }
      if (areas ? FIXED_AREAS.contains(v) : !screenHideable(v)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "not_hideable");
      }
      out.add(v);
    }
    return List.copyOf(out);
  }

  private static Map<String, Object> fields(List<String> areas, List<String> screens) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("hidden_areas", areas);
    m.put("hidden_screens", screens);
    return m;
  }

  /** The stored lists; an unreadable row counts as nothing hidden. */
  private record Stored(List<String> areas, List<String> screens) {}

  private Stored stored() {
    String text = repository.get().orElse(null);
    if (text == null) {
      return new Stored(List.of(), List.of());
    }
    try {
      JsonNode node = JSON.readTree(text);
      return new Stored(
          list(node.get("hidden_areas"), true), list(node.get("hidden_screens"), false));
    } catch (RuntimeException e) {
      LOG.warn("The ui.menu setting cannot be read; the menu shows everything");
      return new Stored(List.of(), List.of());
    }
  }

  /** The valid, hideable ids of a stored list (a stored value is filtered like a new one). */
  private static List<String> list(@Nullable JsonNode array, boolean areas) {
    List<String> out = new ArrayList<>();
    if (array == null || !array.isArray()) {
      return out;
    }
    for (JsonNode e : array) {
      String v = e.isString() ? e.asString() : null;
      if (v != null
          && ID.matcher(v).matches()
          && (areas ? !FIXED_AREAS.contains(v) : screenHideable(v))
          && !out.contains(v)
          && out.size() < MAX_ENTRIES) {
        out.add(v);
      }
    }
    return out;
  }
}
