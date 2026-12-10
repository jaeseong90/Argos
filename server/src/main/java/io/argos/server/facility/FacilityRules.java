/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.facility;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The placement rules of the facility views (docs/25 section 1): racks and structures take grid
 * cells of a room and may not overlap one another or leave the grid; rack items take U positions of
 * a face and may not overlap on that face ({@code full} takes both faces) or leave the rack;
 * statuses roll up worst first. Pure functions, no I/O.
 */
public final class FacilityRules {

  private FacilityRules() {}

  /** Grid columns of a room. */
  public static final int MIN_COLS = 4;

  public static final int MAX_COLS = 60;

  /** Grid rows of a room. */
  public static final int MIN_ROWS = 4;

  public static final int MAX_ROWS = 40;

  /** U of a rack. */
  public static final int MAX_U_HEIGHT = 60;

  public static final int DEFAULT_U_HEIGHT = 42;

  /** U of an item. */
  public static final int MAX_U_SIZE = 20;

  /** Cells of a rack side. */
  public static final int MAX_RACK_CELLS = 2;

  /** The room of an imported room that does not exist. */
  public static final int IMPORT_ROOM_COLS = 20;

  public static final int IMPORT_ROOM_ROWS = 10;

  public static final Set<String> NUMBERINGS = Set.of("bottom_up", "top_down");
  public static final Set<String> FACINGS = Set.of("N", "E", "S", "W");
  public static final Set<String> STRUCTURE_KINDS =
      Set.of("aisle", "wall", "door", "ups", "cooling", "pillar", "pdu", "other");
  public static final Set<String> FACES = Set.of("front", "rear", "full");
  public static final Set<String> ITEM_KINDS =
      Set.of("device", "patch_panel", "blank", "pdu", "other");

  /** The status of an entity, a rack or a room, worst first. */
  public enum Status {
    DOWN,
    WARNING,
    UNKNOWN,
    OK;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The status of an API name, or null. */
    public static Status of(String key) {
      for (Status s : values()) {
        if (s.key().equals(key)) {
          return s;
        }
      }
      return null;
    }
  }

  /** The worst status, or empty without one (an empty rack). */
  public static Optional<Status> worst(Collection<Status> statuses) {
    Status out = null;
    for (Status s : statuses) {
      if (s != null && (out == null || s.compareTo(out) < 0)) {
        out = s;
      }
    }
    return Optional.ofNullable(out);
  }

  /**
   * A rectangle of grid cells.
   *
   * @param x the column (0-based)
   * @param y the row (0-based)
   * @param w columns
   * @param h rows
   */
  public record Cells(int x, int y, int w, int h) {

    /** Whether the two rectangles share a cell. */
    public boolean overlaps(Cells o) {
      return x < o.x + o.w && o.x < x + w && y < o.y + o.h && o.y < y + h;
    }

    /** Whether the rectangle lies inside a grid of {@code cols} by {@code rows}. */
    public boolean inside(int cols, int rows) {
      return x >= 0 && y >= 0 && w >= 1 && h >= 1 && x + w <= cols && y + h <= rows;
    }
  }

  /**
   * U positions of a face.
   *
   * @param start the lowest U (from 1)
   * @param size the U it takes
   * @param face front, rear or full
   */
  public record Span(int start, int size, String face) {

    /** The highest U it takes. */
    public int end() {
      return start + size - 1;
    }

    /** Whether the two items take a U of the same face ({@code full} takes both faces). */
    public boolean conflicts(Span o) {
      boolean sameFace = face.equals("full") || o.face.equals("full") || face.equals(o.face);
      return sameFace && start <= o.end() && o.start <= end();
    }

    /** Whether the item lies inside a rack of {@code uHeight}. */
    public boolean inside(int uHeight) {
      return start >= 1 && size >= 1 && end() <= uHeight;
    }
  }

  /** The first of {@code others} that {@code c} overlaps, or empty. */
  public static <T> Optional<T> overlap(
      Cells c, Collection<T> others, java.util.function.Function<T, Cells> cells) {
    for (T o : others) {
      if (c.overlaps(cells.apply(o))) {
        return Optional.of(o);
      }
    }
    return Optional.empty();
  }

  /** The first of {@code others} that {@code s} conflicts with, or empty. */
  public static <T> Optional<T> conflict(
      Span s, Collection<T> others, java.util.function.Function<T, Span> spans) {
    for (T o : others) {
      if (s.conflicts(spans.apply(o))) {
        return Optional.of(o);
      }
    }
    return Optional.empty();
  }

  /**
   * The first free 1 by 1 cell of a grid, row by row, or empty when the room is full.
   *
   * @param taken the cells of the racks and structures
   */
  public static Optional<Cells> firstFree(int cols, int rows, List<Cells> taken) {
    for (int y = 0; y < rows; y++) {
      for (int x = 0; x < cols; x++) {
        Cells c = new Cells(x, y, 1, 1);
        boolean free = true;
        for (Cells t : taken) {
          if (c.overlaps(t)) {
            free = false;
            break;
          }
        }
        if (free) {
          return Optional.of(c);
        }
      }
    }
    return Optional.empty();
  }

  /** Whether a text holds control characters (newlines and tabs too unless {@code multiline}). */
  public static boolean control(String s, boolean multiline) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if ((c < 0x20 || c == 0x7f) && !(multiline && (c == '\n' || c == '\r' || c == '\t'))) {
        return true;
      }
    }
    return false;
  }
}
