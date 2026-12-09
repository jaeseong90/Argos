/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.trap.TrapDefinition;
import io.argos.server.ndm.trap.TrapIds;
import io.argos.server.ndm.trap.TrapService;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Reads the stored SNMP traps ({@code ndm_trap}, docs/24 sections 8 and 11, ADR-0011 C-307) with
 * the visibility of PD-5: a trap follows its device ({@link NetworkQueries#visibleDevices}), an
 * unmatched trap ({@code device_entity_id = 0}) is shown to administrators only.
 */
@Service
public class NetworkTrapQueries {

  /** Rows per page at most. */
  static final int MAX_LIMIT = 500;

  private static final Pattern NUMERIC_OID = Pattern.compile("^\\.?[0-9]+(\\.[0-9]+)*$");
  private static final Pattern CURSOR = Pattern.compile("^([0-9]{1,15})_([0-9a-f-]{36})$");

  /** The filters of a list request; null or empty means none. */
  record Filter(
      long deviceEntityId,
      @Nullable String severity,
      @Nullable String q,
      @Nullable String match,
      boolean onlyUnmatched) {}

  /** One page. */
  record Page(List<NetworkTrapDtos.Trap> rows, @Nullable String nextCursor) {}

  private final TimeQueries time;
  private final NetworkQueries network;
  private final TrapService traps;

  public NetworkTrapQueries(TimeQueries time, NetworkQueries network, TrapService traps) {
    this.time = time;
    this.network = network;
    this.traps = traps;
  }

  /** The device of a NETWORK_DEVICE entity the principal may see, or 404. */
  NdmDevice visibleDevice(ArgosPrincipal principal, String entityId) {
    return network.device(principal, entityId);
  }

  /** The traps of [from, to) the principal may see, newest first. */
  Page list(
      ArgosPrincipal principal,
      Filter filter,
      Instant from,
      Instant to,
      int limit,
      @Nullable String cursor) {
    boolean admin = principal.hasRole(Role.ADMIN);
    if (filter.onlyUnmatched() && !admin) {
      throw new ApiException(ErrorCode.FORBIDDEN).detail("unmatched", "admin_only");
    }
    Map<Long, NdmDevice> visible = visible(principal);
    if (!admin && visible.isEmpty()) {
      return new Page(List.of(), null);
    }
    QueryParams p =
        QueryParams.create()
            .dateTime64("from", from)
            .dateTime64("to", to)
            .int64("all_devices", admin ? 1 : 0)
            .uint64Array("devices", admin ? List.of() : List.copyOf(visible.keySet()))
            .int64("with_unmatched", admin ? 1 : 0)
            .int64("only_unmatched", filter.onlyUnmatched() ? 1 : 0)
            .uint64("device", filter.deviceEntityId())
            .string("severity", filter.severity() == null ? "" : filter.severity())
            .string("match", filter.match() == null ? "" : filter.match())
            .uint32("limit", limit + 1L);
    String q = filter.q();
    if (q != null && NUMERIC_OID.matcher(q).matches()) {
      p.string("oid", q.startsWith(".") ? q.substring(1) : q).string("name", "");
    } else {
      p.string("oid", "").string("name", q == null ? "" : q);
    }
    if (cursor == null) {
      p.int64("cursor_set", 0).dateTime64("cursor_ts", Instant.EPOCH).string("cursor_id", "");
    } else {
      var m = CURSOR.matcher(cursor);
      if (!m.matches()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cursor", "invalid");
      }
      p.int64("cursor_set", 1)
          .dateTime64("cursor_ts", Instant.ofEpochMilli(Long.parseLong(m.group(1))))
          .string("cursor_id", m.group(2));
    }
    List<NetworkTrapDtos.Trap> rows = new ArrayList<>();
    for (QueryRow r : time.run("ndm/traps", p)) {
      rows.add(trap(r, visible));
    }
    String next = null;
    if (rows.size() > limit) {
      rows = new ArrayList<>(rows.subList(0, limit));
      NetworkTrapDtos.Trap last = rows.get(rows.size() - 1);
      next = last.ts().toEpochMilli() + "_" + last.id();
    }
    return new Page(rows, next);
  }

  /** One trap the principal may see, or 404. */
  NetworkTrapDtos.TrapDetail detail(ArgosPrincipal principal, String idText) {
    UUID id;
    try {
      id = UUID.fromString(idText);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("id", "invalid");
    }
    if (id.version() != 7 || !id.toString().equals(idText.toLowerCase(Locale.ROOT))) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    Instant at = Instant.ofEpochMilli(TrapIds.millis(id));
    QueryParams p =
        QueryParams.create()
            .dateTime64("from", at)
            .dateTime64("to", at.plusMillis(1))
            .string("id", id.toString());
    QueryRow row = null;
    for (QueryRow r : time.run("ndm/trap", p)) {
      row = r;
    }
    if (row == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    long entity = row.getLong("device_entity_id");
    Map<Long, NdmDevice> visible = visible(principal);
    boolean admin = principal.hasRole(Role.ADMIN);
    if (entity == 0 ? !admin : !admin && !visible.containsKey(entity)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    NetworkTrapDtos.Trap trap = trap(row, visible);
    TrapDefinition def = definition(trap.trapOid());
    NetworkTrapDtos.V1 v1 = null;
    if (!row.isNull("v1_enterprise")) {
      v1 =
          new NetworkTrapDtos.V1(
              row.getString("v1_enterprise"),
              (int) row.getLong("v1_generic"),
              row.getLong("v1_specific"),
              row.getString("v1_agent_addr"));
    }
    List<String> oids = row.getStringList("vb_oid");
    List<String> names = row.getStringList("vb_name");
    List<String> types = row.getStringList("vb_type");
    List<String> values = row.getStringList("vb_value");
    List<NetworkTrapDtos.Varbind> varbinds = new ArrayList<>();
    for (int i = 0; i < oids.size(); i++) {
      String name = at(names, i);
      varbinds.add(
          new NetworkTrapDtos.Varbind(
              oids.get(i),
              name == null || name.isEmpty() ? null : name,
              nonNull(at(types, i)),
              nonNull(at(values, i))));
    }
    return new NetworkTrapDtos.TrapDetail(
        trap,
        row.getString("credential_id"),
        v1,
        row.getLongOrNull("uptime_ticks"),
        def == null ? null : def.description(),
        def == null || def.ref().isEmpty() ? null : def.ref(),
        varbinds);
  }

  private @Nullable TrapDefinition definition(String oid) {
    try {
      return traps.definitions().catalog().find(Oid.parse(oid));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private Map<Long, NdmDevice> visible(ArgosPrincipal principal) {
    Map<Long, NdmDevice> out = new HashMap<>();
    for (NdmDevice d : network.visibleDevices(principal)) {
      out.put(d.entityId(), d);
    }
    return out;
  }

  private NetworkTrapDtos.Trap trap(QueryRow r, Map<Long, NdmDevice> devices) {
    long entity = r.getLong("device_entity_id");
    NdmDevice d = entity == 0 ? null : devices.get(entity);
    String name = r.getString("trap_name");
    String mib = r.getString("trap_mib");
    String engine = r.getString("engine_id");
    return new NetworkTrapDtos.Trap(
        r.getString("id"),
        r.getInstant("ts"),
        entity == 0 ? null : EntityIds.format(entity),
        d == null ? null : network.ref(d),
        nonNull(r.getString("namespace")),
        nonNull(r.getString("source")),
        nonNull(r.getString("version")),
        nonNull(r.getString("trap_oid")),
        name == null || name.isEmpty() ? null : name,
        mib == null || mib.isEmpty() ? null : mib,
        nonNull(r.getString("severity")),
        nonNull(r.getString("match_method")),
        r.getStringList("flags"),
        r.getLong("repeat_count"),
        engine == null || engine.isEmpty() ? null : engine,
        (int) r.getLong("varbind_count"));
  }

  private static @Nullable String at(List<String> list, int i) {
    return i < list.size() ? list.get(i) : null;
  }

  private static String nonNull(@Nullable String s) {
    return s == null ? "" : s;
  }
}
