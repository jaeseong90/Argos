/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.facility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.facility.FacilityRules.Cells;
import io.argos.server.facility.FacilityRules.Span;
import io.argos.server.facility.FacilityRules.Status;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-406a~d (grid, U, status, text rules of the facility views) and T-SV-407a~e (the facility
 * CSV) of docs/25 section 3.
 */
@Tag("req:C-322")
class FacilityRulesTest {

  @Test
  @DisplayName(
      "T-SV-406a grid cells: rectangles that share a cell overlap, touching edges do not; a"
          + " rectangle must lie inside the grid")
  void cells() {
    Cells rack = new Cells(2, 3, 2, 1);
    assertThat(rack.overlaps(new Cells(3, 3, 1, 1))).isTrue();
    assertThat(rack.overlaps(new Cells(0, 0, 4, 10))).isTrue();
    assertThat(rack.overlaps(new Cells(4, 3, 1, 1))).as("right edge").isFalse();
    assertThat(rack.overlaps(new Cells(2, 4, 2, 1))).as("next row").isFalse();
    assertThat(rack.overlaps(new Cells(0, 3, 2, 1))).as("left edge").isFalse();
    assertThat(rack.inside(4, 4)).isTrue();
    assertThat(rack.inside(3, 4)).isFalse();
    assertThat(new Cells(0, 3, 1, 1).inside(4, 3)).isFalse();
    assertThat(new Cells(-1, 0, 1, 1).inside(4, 4)).isFalse();
    assertThat(
            FacilityRules.overlap(
                new Cells(1, 1, 1, 1),
                List.of(new Cells(0, 0, 1, 1), new Cells(1, 0, 1, 2)),
                c -> c))
        .contains(new Cells(1, 0, 1, 2));
  }

  @Test
  @DisplayName(
      "T-SV-406b rack U: items of one face conflict when their U ranges meet, front and rear may"
          + " share a U, full takes both faces; an item must end inside the rack")
  void spans() {
    Span server = new Span(10, 2, "front");
    assertThat(server.end()).isEqualTo(11);
    assertThat(server.conflicts(new Span(11, 1, "front"))).isTrue();
    assertThat(server.conflicts(new Span(12, 1, "front"))).isFalse();
    assertThat(server.conflicts(new Span(9, 1, "front"))).isFalse();
    assertThat(server.conflicts(new Span(10, 2, "rear"))).as("the other face").isFalse();
    assertThat(server.conflicts(new Span(11, 1, "full"))).isTrue();
    assertThat(new Span(11, 1, "full").conflicts(new Span(10, 2, "rear"))).isTrue();
    assertThat(new Span(41, 2, "front").inside(42)).isTrue();
    assertThat(new Span(42, 2, "front").inside(42)).isFalse();
    assertThat(new Span(0, 1, "front").inside(42)).isFalse();
    assertThat(
            FacilityRules.conflict(
                new Span(5, 1, "rear"),
                List.of(new Span(1, 4, "rear"), new Span(5, 1, "front"), new Span(4, 2, "full")),
                s -> s))
        .contains(new Span(4, 2, "full"));
  }

  @Test
  @DisplayName(
      "T-SV-406c status roll-up: the worst of down, warning, unknown, ok, and none for an empty"
          + " rack; the API names")
  void worst() {
    assertThat(FacilityRules.worst(List.of(Status.OK, Status.UNKNOWN))).contains(Status.UNKNOWN);
    assertThat(FacilityRules.worst(List.of(Status.OK, Status.WARNING, Status.UNKNOWN)))
        .contains(Status.WARNING);
    assertThat(FacilityRules.worst(List.of(Status.WARNING, Status.DOWN))).contains(Status.DOWN);
    assertThat(FacilityRules.worst(List.of())).isEmpty();
    List<Status> withNull = new ArrayList<>(Arrays.asList(null, Status.OK));
    assertThat(FacilityRules.worst(withNull)).contains(Status.OK);
    assertThat(List.of(Status.values()))
        .extracting(Status::key)
        .containsExactly("down", "warning", "unknown", "ok");
    assertThat(Status.of("warning")).isEqualTo(Status.WARNING);
    assertThat(Status.of("empty")).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-406d the first free cell of an imported rack is row by row past racks and structures;"
          + " a full room has none; names refuse control characters, notes allow line breaks")
  void firstFreeAndText() {
    assertThat(FacilityRules.firstFree(4, 4, List.of())).contains(new Cells(0, 0, 1, 1));
    assertThat(FacilityRules.firstFree(4, 4, List.of(new Cells(0, 0, 3, 1), new Cells(3, 0, 1, 2))))
        .contains(new Cells(0, 1, 1, 1));
    assertThat(FacilityRules.firstFree(4, 4, List.of(new Cells(0, 0, 4, 4)))).isEmpty();
    assertThat(FacilityRules.control("rack A01", false)).isFalse();
    assertThat(FacilityRules.control("rack\u0000A01", false)).isTrue();
    assertThat(FacilityRules.control("line\nbreak", false)).isTrue();
    assertThat(FacilityRules.control("line\nbreak\twith tab", true)).isFalse();
    assertThat(FacilityRules.control("bell\u0007", true)).isTrue();
    assertThat(FacilityRules.control("del\u007f", true)).isTrue();
  }

  private static final String HEADER = "site,room,rack,u_start,u_size,face,entity,label,kind\n";

  @Test
  @DisplayName(
      "T-SV-407a the CSV: header names in any case and order, quoted fields with commas, doubled"
          + " quotes and line breaks, a byte order mark, CRLF and blank lines; rows are numbered"
          + " from 1 after the header")
  // CRLF, a byte order mark and blank lines are the point: a text block would hide them.
  @SuppressWarnings("StringConcatToTextBlock")
  void csvParses() {
    String text =
        "﻿\r\nKind,Site,ROOM,rack,u_start,face,label,entity,u_size\r\n"
            + "device,Seoul DC,Hall A,A01,10,front,,sw-core-1,2\r\n"
            + "\r\n"
            + "patch_panel,\"Seoul, DC\",Hall A,A01,1,rear,\"Patch \"\"P1\"\"\nfloor\",,1\n";
    List<FacilityCsv.Row> rows = FacilityCsv.parse(text, 10);
    assertThat(rows).hasSize(2);
    FacilityCsv.Row first = rows.get(0);
    assertThat(first.line()).isEqualTo(1);
    assertThat(first.get("site")).isEqualTo("Seoul DC");
    assertThat(first.get("entity")).isEqualTo("sw-core-1");
    assertThat(first.get("u_size")).isEqualTo("2");
    assertThat(first.get("label")).isEmpty();
    FacilityCsv.Row second = rows.get(1);
    assertThat(second.line()).isEqualTo(2);
    assertThat(second.get("site")).isEqualTo("Seoul, DC");
    assertThat(second.get("label")).isEqualTo("Patch \"P1\"\nfloor");
    assertThat(second.values()).doesNotContainKey("_extra");
  }

  @Test
  @DisplayName(
      "T-SV-407b the CSV header: an unknown, a duplicate or a missing required column refuses the"
          + " file; optional columns may be absent")
  void csvHeader() {
    assertThat(reason(() -> FacilityCsv.parse("site,room,rack,u_start,face,owner\n", 10)))
        .isEqualTo("unknown_column:owner");
    assertThat(reason(() -> FacilityCsv.parse("site,room,rack,u_start,face,Site\n", 10)))
        .isEqualTo("duplicate_column:site");
    assertThat(reason(() -> FacilityCsv.parse("site,room,rack,face\n", 10)))
        .isEqualTo("missing_column:u_start");
    assertThat(reason(() -> FacilityCsv.parse("\n\n", 10))).isEqualTo("empty");
    List<FacilityCsv.Row> rows =
        FacilityCsv.parse("site,room,rack,u_start,face\nS,R,K,1,front", 10);
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).get("label")).as("an absent column is empty").isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-407c the CSV rows: an unterminated quote refuses the file, more rows than allowed"
          + " refuse it, a row with more fields than the header is marked")
  void csvRows() {
    assertThat(reason(() -> FacilityCsv.parse(HEADER + "S,R,K,1,1,front,,\"open,x\n", 10)))
        .isEqualTo("unterminated_quote");
    assertThat(reason(() -> FacilityCsv.parse(HEADER + "a\nb\nc\n", 2))).isEqualTo("too_many_rows");
    List<FacilityCsv.Row> rows = FacilityCsv.parse(HEADER + "S,R,K,1,1,front,,L,other,extra\n", 2);
    assertThat(rows.get(0).values()).containsEntry("_extra", "true");
  }

  @Test
  @DisplayName(
      "T-SV-407d a field longer than 1024 characters is cut at 1025 so the row rules refuse it;"
          + " formula-looking text stays text")
  void csvFieldLimit() {
    String longLabel = "x".repeat(5000);
    List<FacilityCsv.Row> rows =
        FacilityCsv.parse(HEADER + "S,R,K,1,1,front,," + longLabel + ",other\n", 2);
    assertThat(rows.get(0).get("label")).hasSize(FacilityCsv.MAX_FIELD + 1);
    List<FacilityCsv.Row> formula =
        FacilityCsv.parse(HEADER + "S,R,K,1,1,front,,=HYPERLINK(\"x\"),other\n", 2);
    assertThat(formula.get(0).get("label")).isEqualTo("=HYPERLINK(\"x\")");
  }

  @Test
  @DisplayName("T-SV-407e the CSV columns are the nine of docs/25 section 3.4")
  void csvColumns() {
    assertThat(FacilityCsv.COLUMNS)
        .containsExactly(
            "site", "room", "rack", "u_start", "u_size", "face", "entity", "label", "kind");
    assertThat(FacilityCsv.REQUIRED)
        .containsExactlyInAnyOrder("site", "room", "rack", "u_start", "face");
    assertThatThrownBy(() -> FacilityCsv.parse("", 1)).isInstanceOf(FacilityCsv.CsvException.class);
  }

  private static String reason(Runnable r) {
    try {
      r.run();
    } catch (FacilityCsv.CsvException e) {
      return e.reason();
    }
    throw new AssertionError("expected a refused file");
  }
}
