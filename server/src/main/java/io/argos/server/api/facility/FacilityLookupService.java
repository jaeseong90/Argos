/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.CursorCodec;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.facility.FacilityRules;
import io.argos.server.storage.postgres.facility.FacilityRepository;
import io.argos.server.storage.postgres.facility.FacilityRepository.Placement;
import io.argos.server.storage.postgres.facility.FacilityRepository.TextHit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The unplaced entities panel (docs/26 section 4.6) and facility find (docs/26 section 3.1.6,
 * ADR-0011 C-328). Both read only what the user may see (SEC-135): an unplaced entity is a
 * monitored network device, host or database the user may see that no rack holds; a find hit is a
 * mounted entity the user may see (by name or address), an item label (not of an item whose entity
 * the user may not see) or a rack name.
 */
@Service
public class FacilityLookupService {

  /** Unplaced entities per page. */
  static final int MAX_UNPLACED = 200;

  /** Find hits at most. */
  static final int MAX_HITS = 50;

  /** Characters of a find or filter text. */
  static final int MAX_QUERY = 64;

  /** Characters of the name kept in a cursor. */
  private static final int CURSOR_NAME_CHARS = 64;

  private static final Set<String> KINDS = EntityStatusService.KINDS;

  private final FacilityRepository repo;
  private final EntityStatusService statuses;
  private final CursorCodec cursors;

  public FacilityLookupService(
      FacilityRepository repo, EntityStatusService statuses, CursorCodec cursors) {
    this.repo = repo;
    this.statuses = statuses;
    this.cursors = cursors;
  }

  /** The entities no rack holds, by name; a page of {@value #MAX_UNPLACED}. */
  ResponseEnvelope<List<FacilityBatchDtos.Unplaced>> unplaced(
      ArgosPrincipal p, @Nullable String kind, @Nullable String q, @Nullable String cursor) {
    if (kind != null && !kind.isBlank() && !KINDS.contains(kind)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("kind", "invalid");
    }
    String text = query(q, false);
    String scope = "facility_unplaced|" + (kind == null ? "" : kind) + "|" + text;
    String afterName = null;
    long afterId = -1;
    if (cursor != null && !cursor.isEmpty()) {
      List<String> v = cursors.decode(scope, cursor);
      if (v.size() != 2) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("cursor", "invalid");
      }
      afterName = v.get(0);
      try {
        afterId = EntityIds.parse(v.get(1));
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("cursor", "invalid");
      }
    }
    Map<Long, EntityStatusService.Info> all = statuses.mountable(p);
    Set<Long> mounted = repo.mountedEntityIds();
    List<EntityStatusService.Info> rows = new ArrayList<>();
    for (EntityStatusService.Info i : all.values()) {
      if (mounted.contains(i.id())
          || (kind != null && !kind.isBlank() && !kind.equals(i.kind()))
          || !matches(i, text)) {
        continue;
      }
      rows.add(i);
    }
    rows.sort(
        Comparator.comparing(FacilityLookupService::sortName)
            .thenComparing((x, y) -> Long.compareUnsigned(x.id(), y.id())));
    List<FacilityBatchDtos.Unplaced> out = new ArrayList<>();
    boolean more = false;
    EntityStatusService.Info last = null;
    for (EntityStatusService.Info i : rows) {
      if (afterName != null) {
        int c = sortName(i).compareTo(afterName);
        if (c < 0 || (c == 0 && Long.compareUnsigned(i.id(), afterId) <= 0)) {
          continue;
        }
      }
      if (out.size() == MAX_UNPLACED) {
        more = true;
        break;
      }
      out.add(new FacilityBatchDtos.Unplaced(i.ref(), i.status().key()));
      last = i;
    }
    String next = null;
    if (more && last != null) {
      next = cursors.encode(scope, List.of(sortName(last), EntityIds.format(last.id())));
    }
    return ResponseEnvelope.builder(out).truncated(more).nextCursor(next).build();
  }

  /** Where entities, labels and racks matching a text are; at most {@value #MAX_HITS}. */
  List<FacilityBatchDtos.SearchHit> search(ArgosPrincipal p, @Nullable String q) {
    String text = query(q, true);
    List<FacilityBatchDtos.SearchHit> out = new ArrayList<>();
    // Mounted entities the user may see, by name or address.
    Map<Long, EntityStatusService.Info> visible = statuses.mountable(p);
    Set<Long> mounted = repo.mountedEntityIds();
    List<Long> matching = new ArrayList<>();
    for (EntityStatusService.Info i : visible.values()) {
      if (mounted.contains(i.id()) && matches(i, text)) {
        matching.add(i.id());
      }
    }
    for (Placement x : repo.placementsOf(matching, MAX_HITS)) {
      EntityStatusService.Info i = visible.get(x.entityId());
      out.add(
          new FacilityBatchDtos.SearchHit(
              "entity",
              i == null ? null : i.ref(),
              null,
              x.siteId().toString(),
              x.siteName(),
              x.roomId().toString(),
              x.roomName(),
              x.rackId().toString(),
              x.rackName(),
              x.itemId().toString(),
              x.uStart(),
              x.uSize(),
              x.face()));
    }
    // Racks by name and item labels (not of items whose entity is hidden).
    List<TextHit> hits = repo.textHits(text, MAX_HITS);
    Set<Long> entities = new HashSet<>();
    for (TextHit h : hits) {
      if (h.entityId() != null) {
        entities.add(h.entityId());
      }
    }
    Set<Long> seen = statuses.visible(p, entities);
    for (TextHit h : hits) {
      if (out.size() >= MAX_HITS) {
        break;
      }
      if (h.itemId() == null) {
        out.add(
            new FacilityBatchDtos.SearchHit(
                "rack",
                null,
                null,
                h.siteId().toString(),
                h.siteName(),
                h.roomId().toString(),
                h.roomName(),
                h.rackId().toString(),
                h.rackName(),
                null,
                null,
                null,
                null));
        continue;
      }
      if (h.entityId() != null && !seen.contains(h.entityId())) {
        continue;
      }
      out.add(
          new FacilityBatchDtos.SearchHit(
              "label",
              null,
              h.label(),
              h.siteId().toString(),
              h.siteName(),
              h.roomId().toString(),
              h.roomName(),
              h.rackId().toString(),
              h.rackName(),
              h.itemId().toString(),
              h.uStart(),
              h.uSize(),
              h.face()));
    }
    return out.size() > MAX_HITS ? List.copyOf(out.subList(0, MAX_HITS)) : out;
  }

  private static String query(@Nullable String q, boolean required) {
    if (q == null || q.isBlank()) {
      if (required) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("q", "required");
      }
      return "";
    }
    String s = q.strip();
    if (s.length() > MAX_QUERY) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("q", "length");
    }
    if (FacilityRules.control(s, false)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("q", "control_character");
    }
    return s.toLowerCase(Locale.ROOT);
  }

  private static boolean matches(EntityStatusService.Info i, String text) {
    if (text.isEmpty()) {
      return true;
    }
    return i.name().toLowerCase(Locale.ROOT).contains(text)
        || (i.address() != null && i.address().toLowerCase(Locale.ROOT).contains(text));
  }

  private static String sortName(EntityStatusService.Info i) {
    String n = i.name().toLowerCase(Locale.ROOT);
    return n.length() <= CURSOR_NAME_CHARS ? n : n.substring(0, CURSOR_NAME_CHARS);
  }
}
