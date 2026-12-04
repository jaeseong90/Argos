/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.crash;

import io.argos.agent.core.command.EnvMasker;
import io.argos.agent.core.transport.Utf8;
import io.argos.proto.ProtocolLimits;
import java.io.IOException;
import java.io.Reader;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The allow list of a HotSpot fatal error log ({@code hs_err_pid<pid>.log}, ADR-0010 C-282 (2), 10
 * §12.3): reads the file line by line and keeps only
 *
 * <ul>
 *   <li>the summary header (the {@code #} lines at the top: error kind, signal, problematic frame,
 *       JRE and VM version);
 *   <li>of the SUMMARY section, {@code Command Line:}, {@code Host:} and {@code Time:};
 *   <li>of the THREAD section, the {@code Current thread} line, the {@code Stack:} line, the {@code
 *       siginfo:} line and the {@code Native frames:} and {@code Java frames:} blocks;
 *   <li>of the PROCESS section, the {@code Heap:} block, {@code Heap address:} and the {@code VM
 *       Arguments:} lines {@code jvm_args:}, {@code java_command:}, {@code java_class_path
 *       (initial):} and {@code Launcher Type:};
 *   <li>of the SYSTEM section, the {@code OS:} block (os-release, uname, libc, rlimit, load), the
 *       {@code CPU:} and {@code Memory:} lines, {@code vm_info:}, the JDK 8 {@code time:} and
 *       {@code elapsed time:} lines and {@code END.}.
 * </ul>
 *
 * Everything else is dropped, in particular registers, register to memory mapping, top of stack,
 * instructions, stack slot mapping, the thread list, event logs (exception messages), global flags,
 * environment variables, signal handlers, dynamic libraries, the memory map and {@code
 * /proc/meminfo}: they may hold memory contents, collected data or secrets. A heading or line this
 * filter does not know is dropped (allow list, never a deny list).
 *
 * <p>Every kept line is masked with the SEC-20 rules of the environment dump ({@link EnvMasker}):
 * whitespace separated items, {@code -Dkey=value}, {@code --key=value} and also a bare {@code
 * key=value} get the key rule, every item the value rules (JWT, URL credentials, {@code password=},
 * AWS key ids, long base64 or hex runs). The body is cut at {@value #MAX_BODY_BYTES} bytes, a line
 * at {@value #MAX_LINE_CHARS} characters, and at most {@value #MAX_READ_CHARS} characters of the
 * file are read.
 */
public final class HsErrFilter {
  /** Body bytes at most (the {@code CrashReport.body} cap). */
  public static final int MAX_BODY_BYTES = ProtocolLimits.MAX_CRASH_BODY_BYTES;

  /** Characters of one line at most; the rest of the line is skipped. */
  static final int MAX_LINE_CHARS = 4_096;

  /** Characters of the file read at most (16 MiB). */
  static final long MAX_READ_CHARS = 16L * 1024 * 1024;

  private static final Pattern SECTION =
      Pattern.compile("^-{3,}\\s+([A-Z](?: [A-Z])+)\\s+-{3,}\\s*$");

  private static final Pattern BARE_KEY_VALUE = Pattern.compile("^([A-Za-z0-9_.\\-]+)=(.*)$");

  private static final String FATAL_HEADER = "A fatal error has been detected";

  private static final DateTimeFormatter WITH_ZONE =
      DateTimeFormatter.ofPattern("MMM d HH:mm:ss yyyy z", Locale.US);

  private static final DateTimeFormatter WITHOUT_ZONE =
      DateTimeFormatter.ofPattern("MMM d HH:mm:ss yyyy", Locale.US);

  private enum Section {
    HEADER,
    SUMMARY,
    THREAD,
    PROCESS,
    SYSTEM,
    OTHER
  }

  /** The kept part of one file. */
  public static final class Result {
    private final String body;
    private final String summary;
    private final long crashTsMs;
    private final boolean truncated;

    Result(String body, String summary, long crashTsMs, boolean truncated) {
      this.body = body;
      this.summary = summary;
      this.crashTsMs = crashTsMs;
      this.truncated = truncated;
    }

    /** The allowed sections, masked, at most {@value #MAX_BODY_BYTES} bytes. */
    public String body() {
      return body;
    }

    /** The first error line of the header, masked (empty when there is none). */
    public String summary() {
      return summary;
    }

    /** The crash time of the {@code Time:} line, epoch ms, or 0 when unknown. */
    public long crashTsMs() {
      return crashTsMs;
    }

    /** The body or the file was cut. */
    public boolean truncated() {
      return truncated;
    }
  }

  private final EnvMasker masker;

  /** A filter with the built-in masking rules and the operator's env-dump patterns. */
  public HsErrFilter(EnvMasker masker) {
    this.masker = masker == null ? EnvMasker.builtIn() : masker;
  }

  /** Filters the text read from {@code in} (not closed). */
  public Result filter(Reader in) throws IOException {
    StringBuilder body = new StringBuilder(8 * 1024);
    int[] bodyBytes = {0};
    boolean truncated = false;
    String summary = "";
    long crashTs = 0;
    Section section = Section.HEADER;
    // A kept block runs until the next blank line; vmArgs: inside "VM Arguments:".
    boolean block = false;
    boolean vmArgs = false;
    LineReader lines = new LineReader(in);
    String line;
    while ((line = lines.next()) != null) {
      if (lines.cut()) {
        truncated = true;
      }
      String trimmed = line.trim();
      Matcher heading = SECTION.matcher(trimmed);
      if (heading.matches()) {
        section = section(heading.group(1));
        block = false;
        vmArgs = false;
        truncated |= !append(body, bodyBytes, "", trimmed);
        continue;
      }
      if (trimmed.isEmpty()) {
        block = false;
        vmArgs = false;
        continue;
      }
      String kept = null;
      switch (section) {
        case HEADER:
          if (trimmed.startsWith("#")) {
            kept = mask(trimmed);
            String text = trimmed.substring(1).trim();
            if (summary.isEmpty() && !text.isEmpty() && !text.startsWith(FATAL_HEADER)) {
              summary = Utf8.cut(mask(text), ProtocolLimits.MAX_CRASH_SUMMARY_BYTES);
            }
          }
          break;
        case SUMMARY:
          if (trimmed.startsWith("Command Line:")) {
            kept = prefixed(trimmed, "Command Line:");
          } else if (trimmed.startsWith("Host:")) {
            kept = mask(trimmed);
          } else if (trimmed.startsWith("Time:")) {
            kept = mask(trimmed);
            crashTs = crashTs == 0 ? parseTime(trimmed.substring(5)) : crashTs;
          }
          break;
        case THREAD:
          if (block) {
            kept = mask(line);
          } else if (trimmed.startsWith("Native frames:") || trimmed.startsWith("Java frames:")) {
            block = true;
            kept = trimmed;
          } else if (trimmed.startsWith("Current thread")
              || trimmed.startsWith("Stack: [")
              || trimmed.startsWith("siginfo:")) {
            kept = mask(trimmed);
          }
          break;
        case PROCESS:
          if (block) {
            kept = mask(line);
          } else if (vmArgs) {
            kept = vmArgument(trimmed);
          } else if (trimmed.equals("Heap:")) {
            block = true;
            kept = trimmed;
          } else if (trimmed.startsWith("Heap address:")) {
            kept = mask(trimmed);
          } else if (trimmed.equals("VM Arguments:")) {
            vmArgs = true;
            kept = trimmed;
          }
          break;
        case SYSTEM:
          if (block) {
            kept = mask(line);
          } else if (trimmed.startsWith("OS:")) {
            // JDK 9+: "OS:" then the os-release lines; JDK 8: "OS:<first line>".
            block = true;
            kept = mask(trimmed);
          } else if (trimmed.startsWith("uname:")
              || trimmed.startsWith("libc:")
              || trimmed.startsWith("CPU:")
              || trimmed.startsWith("Memory:")
              || trimmed.startsWith("vm_info:")
              || trimmed.startsWith("elapsed time:")
              || trimmed.equals("END.")) {
            kept = mask(trimmed);
          } else if (trimmed.startsWith("time:")) {
            kept = mask(trimmed);
            crashTs = crashTs == 0 ? parseTime(trimmed.substring(5)) : crashTs;
          }
          break;
        case OTHER:
        default:
          break;
      }
      if (kept != null && !append(body, bodyBytes, null, kept)) {
        truncated = true;
        break;
      }
    }
    if (lines.capped()) {
      truncated = true;
    }
    return new Result(body.toString(), summary, crashTs, truncated);
  }

  private static Section section(String spaced) {
    String name = spaced.replace(" ", "");
    if (name.equals("SUMMARY")) {
      return Section.SUMMARY;
    }
    if (name.equals("THREAD")) {
      return Section.THREAD;
    }
    if (name.equals("PROCESS")) {
      return Section.PROCESS;
    }
    if (name.equals("SYSTEM")) {
      return Section.SYSTEM;
    }
    return Section.OTHER;
  }

  /** One line of the VM Arguments block, or null when it is not an allowed one. */
  private String vmArgument(String trimmed) {
    String[] allowed = {"jvm_args:", "java_command:", "java_class_path (initial):"};
    for (String prefix : allowed) {
      if (trimmed.startsWith(prefix)) {
        return prefixed(trimmed, prefix);
      }
    }
    if (trimmed.startsWith("Launcher Type:")) {
      return mask(trimmed);
    }
    return null;
  }

  /** {@code prefix} kept, the rest masked as a command line. */
  private String prefixed(String line, String prefix) {
    return prefix + mask(line.substring(prefix.length()));
  }

  /**
   * Masks one line item by item (whitespace kept): a bare {@code key=value} whose key matches the
   * key rule loses its value; every other item goes through {@link EnvMasker#maskArgument}. If
   * masking fails the whole line is masked.
   */
  String mask(String line) {
    try {
      StringBuilder out = new StringBuilder(line.length() + 16);
      int i = 0;
      int n = line.length();
      while (i < n) {
        char c = line.charAt(i);
        if (Character.isWhitespace(c)) {
          out.append(c);
          i++;
          continue;
        }
        int start = i;
        while (i < n && !Character.isWhitespace(line.charAt(i))) {
          i++;
        }
        out.append(item(line.substring(start, i)));
      }
      return out.toString();
    } catch (RuntimeException | StackOverflowError e) {
      return EnvMasker.mask(line);
    }
  }

  private String item(String item) {
    Matcher kv = BARE_KEY_VALUE.matcher(item);
    if (kv.matches() && masker.keyMatches(kv.group(1))) {
      return kv.group(1) + "=" + EnvMasker.mask(kv.group(2));
    }
    String masked = masker.maskArgument(item);
    return masked == null ? "" : masked;
  }

  /** Appends a line; false (nothing appended) when the body would pass its cap. */
  private static boolean append(StringBuilder body, int[] bytes, String before, String line) {
    String text = (before == null ? "" : before) + line + "\n";
    int size = utf8Length(text);
    if (bytes[0] + size > MAX_BODY_BYTES) {
      return false;
    }
    body.append(text);
    bytes[0] += size;
    return true;
  }

  /** UTF-8 bytes of {@code text}. */
  static int utf8Length(String text) {
    int bytes = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x80) {
        bytes += 1;
      } else if (c < 0x800) {
        bytes += 2;
      } else if (Character.isHighSurrogate(c)
          && i + 1 < text.length()
          && Character.isLowSurrogate(text.charAt(i + 1))) {
        bytes += 4;
        i++;
      } else {
        bytes += 3;
      }
    }
    return bytes;
  }

  /**
   * The crash time of a {@code Time:} (JDK 9+) or {@code time:} (JDK 8) value such as {@code Thu
   * Dec 3 10:15:30 2026 KST elapsed time: 12 seconds}: epoch ms, or 0 when it cannot be read (the
   * server then uses the file's modification time). A value without a zone is read in this JVM's
   * zone (the same host).
   */
  static long parseTime(String value) {
    if (value == null) {
      return 0;
    }
    String text = value;
    int elapsed = text.indexOf("elapsed time");
    if (elapsed >= 0) {
      text = text.substring(0, elapsed);
    }
    text = text.trim().replaceAll("\\s+", " ");
    if (text.isEmpty()) {
      return 0;
    }
    // The day of the week is left out: the date alone decides (a wrong weekday never rejects it).
    text = text.replaceFirst("^[A-Za-z]{3} ", "");
    try {
      return ZonedDateTime.parse(text, WITH_ZONE).toInstant().toEpochMilli();
    } catch (RuntimeException ignored) {
      // Without a zone, or another zone text.
    }
    try {
      return LocalDateTime.parse(text, WITHOUT_ZONE)
          .atZone(ZoneId.systemDefault())
          .toInstant()
          .toEpochMilli();
    } catch (RuntimeException ignored) {
      // Not a time.
    }
    return 0;
  }

  /**
   * Lines of at most {@value #MAX_LINE_CHARS} characters ({@link #cut()} after a longer one),
   * reading at most {@value #MAX_READ_CHARS} characters ({@link #capped()}).
   */
  static final class LineReader {
    private final Reader in;
    private final char[] buffer = new char[8 * 1024];
    private int position;
    private int limit;
    private long read;
    private boolean cut;
    private boolean capped;
    private boolean eof;

    LineReader(Reader in) {
      this.in = in;
    }

    /** The next line without its terminator, or null at the end. */
    String next() throws IOException {
      if (eof) {
        return null;
      }
      cut = false;
      StringBuilder line = new StringBuilder(128);
      boolean any = false;
      while (true) {
        if (position >= limit) {
          if (read >= MAX_READ_CHARS) {
            capped = true;
            eof = true;
            return any ? line.toString() : null;
          }
          int n = in.read(buffer, 0, buffer.length);
          if (n <= 0) {
            eof = true;
            return any ? line.toString() : null;
          }
          position = 0;
          limit = n;
          read += n;
        }
        char c = buffer[position++];
        any = true;
        if (c == '\n') {
          return line.toString();
        }
        if (c == '\r') {
          continue;
        }
        if (line.length() < MAX_LINE_CHARS) {
          line.append(c);
        } else {
          cut = true;
        }
      }
    }

    /** The last line was longer than {@value #MAX_LINE_CHARS} characters. */
    boolean cut() {
      return cut;
    }

    /** The read stopped at {@value #MAX_READ_CHARS} characters. */
    boolean capped() {
      return capped;
    }
  }
}
