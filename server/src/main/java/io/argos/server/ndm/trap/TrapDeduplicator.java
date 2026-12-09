/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The repeat summary of docs/24 section 8.6: the first notification of a key (device, trap OID,
 * varbind hash) is stored at once and opens a 60 second window; repeats inside the window are only
 * counted, and when the window ends one summary row is stored ({@code repeat_count} = repeats, flag
 * {@code dedup_summary}) carrying the last repeat. At most {@link TrapLimits#DEDUP_KEYS} windows
 * are open; when full, the oldest window is closed early (its summary is returned like any other).
 * Not thread-safe: the processor thread owns it.
 */
public final class TrapDeduplicator {

  /**
   * The key.
   *
   * @param deviceEntityId the device (0 when unmatched)
   * @param source the source when unmatched, empty otherwise
   * @param trapOid the notification OID
   * @param varbindHash the hash of the stable varbinds ({@link TrapProcessor#varbindHash})
   */
  public record Key(long deviceEntityId, String source, String trapOid, long varbindHash) {

    /** Checks. */
    public Key {
      Objects.requireNonNull(source, "source");
      Objects.requireNonNull(trapOid, "trapOid");
    }
  }

  private static final class Window {
    final Instant opened;
    long repeats;
    TrapRecord last;

    Window(Instant opened, TrapRecord first) {
      this.opened = opened;
      this.last = first;
    }
  }

  private final Duration window;
  private final int maxKeys;
  private final Map<Key, Window> open = new LinkedHashMap<>();

  /** The 60 second window of docs/24 section 8.6. */
  public TrapDeduplicator() {
    this(TrapLimits.DEDUP_WINDOW, TrapLimits.DEDUP_KEYS);
  }

  TrapDeduplicator(Duration window, int maxKeys) {
    this.window = window;
    this.maxKeys = maxKeys;
  }

  /**
   * Offers one notification at {@code now}.
   *
   * @return true when it is the first of its window (store it), false when it was counted
   */
  public boolean offer(Key key, TrapRecord record, Instant now, List<TrapRecord> closedOut) {
    Window w = open.get(key);
    if (w != null && now.isBefore(w.opened.plus(window))) {
      w.repeats++;
      w.last = record;
      return false;
    }
    if (w != null) {
      open.remove(key);
      summary(w, closedOut);
    }
    if (open.size() >= maxKeys) {
      Iterator<Window> it = open.values().iterator();
      Window eldest = it.next();
      it.remove();
      summary(eldest, closedOut);
    }
    open.put(key, new Window(now, record));
    return true;
  }

  /** Closes the windows that ended at {@code now} and returns their summary rows. */
  public List<TrapRecord> expire(Instant now) {
    List<TrapRecord> out = new ArrayList<>();
    Iterator<Window> it = open.values().iterator();
    while (it.hasNext()) {
      Window w = it.next();
      if (!now.isBefore(w.opened.plus(window))) {
        it.remove();
        summary(w, out);
      }
    }
    return out;
  }

  /** Closes every window (shutdown). */
  public List<TrapRecord> closeAll() {
    List<TrapRecord> out = new ArrayList<>();
    for (Window w : open.values()) {
      summary(w, out);
    }
    open.clear();
    return out;
  }

  /** Windows open now. */
  public int openWindows() {
    return open.size();
  }

  private static void summary(Window w, List<TrapRecord> out) {
    if (w.repeats == 0) {
      return;
    }
    TrapRecord l = w.last;
    List<String> flags = new ArrayList<>(l.flags());
    flags.remove(TrapRecord.DEDUP_SUMMARY);
    flags.add(TrapRecord.DEDUP_SUMMARY);
    out.add(
        new TrapRecord(
            TrapIds.next(l.ts()),
            l.ts(),
            l.deviceEntityId(),
            l.namespace(),
            l.source(),
            l.version(),
            l.credentialId(),
            l.trapOid(),
            l.trapName(),
            l.trapMib(),
            l.severity(),
            l.v1(),
            l.engineIdHex(),
            l.matchMethod(),
            flags,
            w.repeats,
            l.uptimeTicks(),
            l.varbinds()));
  }
}
