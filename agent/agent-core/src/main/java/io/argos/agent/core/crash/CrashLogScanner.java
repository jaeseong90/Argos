/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.crash;

import io.argos.agent.core.transport.Utf8;
import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.CrashReport;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the JVM crash logs of earlier processes (ADR-0010 C-282 (2), 10 §12.3) and turns them into
 * {@link CrashReport}s with the allowed sections only ({@link HsErrFilter}).
 *
 * <p>Where: the directory of {@code -XX:ErrorFile} (its file name with {@code %p} as the pid, plus
 * the default {@code hs_err_pid<pid>.log}), the working directory ({@code user.dir}), {@code
 * java.io.tmpdir} and the directories of {@code diagnostics.crash-log.paths}; each directory once.
 * Which: regular files (never a symbolic link, read without following links) named like that,
 * modified within {@value #MAX_AGE_DAYS} days, whose pid is not this process's, newest first, at
 * most {@value #MAX_FILES}. At most {@value #MAX_ENTRIES_PER_DIRECTORY} directory entries are
 * looked at per directory. The original files are only read, never changed or deleted.
 *
 * <p>Runs on an agent thread; does file I/O; never throws (an unreadable directory or file is
 * skipped).
 */
public final class CrashLogScanner {
  /** Files reported per agent start at most. */
  public static final int MAX_FILES = 5;

  /** Files older than this are not reported. */
  static final int MAX_AGE_DAYS = 7;

  /** Directory entries examined per directory at most. */
  static final int MAX_ENTRIES_PER_DIRECTORY = 10_000;

  /** Directories searched at most (the configured ones included). */
  static final int MAX_DIRECTORIES = 24;

  private static final Pattern DEFAULT_NAME = Pattern.compile("hs_err_pid(\\d+)\\.log");

  /** One directory and the file names it may hold. */
  static final class Location {
    final Path directory;
    final List<Pattern> names;

    Location(Path directory, List<Pattern> names) {
      this.directory = directory;
      this.names = names;
    }
  }

  /** A candidate file. */
  static final class Candidate {
    final Path path;
    final String name;
    final long size;
    final long mtimeMs;
    final long pid;

    Candidate(Path path, String name, long size, long mtimeMs, long pid) {
      this.path = path;
      this.name = name;
      this.size = size;
      this.mtimeMs = mtimeMs;
      this.pid = pid;
    }
  }

  private final List<Location> locations;
  private final long currentPid;
  private final HsErrFilter filter;

  CrashLogScanner(List<Location> locations, long currentPid, HsErrFilter filter) {
    this.locations = locations;
    this.currentPid = currentPid;
    this.filter = filter;
  }

  /**
   * The scanner of this JVM: {@code errorFile} is the value of {@code -XX:ErrorFile} (null when not
   * set), {@code extra} the configured directories.
   */
  static CrashLogScanner of(
      String errorFile,
      String workingDirectory,
      String tmpDirectory,
      List<String> extra,
      long currentPid,
      HsErrFilter filter) {
    List<Location> out = new ArrayList<Location>();
    Set<Path> seen = new HashSet<Path>();
    Path base = path(workingDirectory);
    if (errorFile != null && !errorFile.trim().isEmpty()) {
      Path file = path(errorFile.trim());
      if (file != null) {
        if (!file.isAbsolute() && base != null) {
          file = base.resolve(file);
        }
        Path dir = file.getParent();
        Path fileName = file.getFileName();
        if (dir != null && fileName != null) {
          List<Pattern> names = new ArrayList<Pattern>();
          names.add(errorFilePattern(fileName.toString()));
          names.add(DEFAULT_NAME);
          add(out, seen, dir, names);
        }
      }
    }
    add(out, seen, base, Collections.singletonList(DEFAULT_NAME));
    add(out, seen, path(tmpDirectory), Collections.singletonList(DEFAULT_NAME));
    if (extra != null) {
      for (String dir : extra) {
        Path p = path(dir);
        if (p != null && !p.isAbsolute() && base != null) {
          p = base.resolve(p);
        }
        add(out, seen, p, Collections.singletonList(DEFAULT_NAME));
      }
    }
    return new CrashLogScanner(out, currentPid, filter);
  }

  private static void add(List<Location> out, Set<Path> seen, Path dir, List<Pattern> names) {
    if (dir == null || out.size() >= MAX_DIRECTORIES) {
      return;
    }
    Path normalized = dir.toAbsolutePath().normalize();
    if (seen.add(normalized)) {
      out.add(new Location(normalized, names));
    }
  }

  private static Path path(String value) {
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    try {
      return Paths.get(value.trim());
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * The file names of an {@code -XX:ErrorFile} file name: {@code %p} is the pid (group 1), {@code
   * %%} a percent sign, every other character literal.
   */
  static Pattern errorFilePattern(String fileName) {
    StringBuilder regex = new StringBuilder();
    StringBuilder literal = new StringBuilder();
    boolean pid = false;
    for (int i = 0; i < fileName.length(); i++) {
      char c = fileName.charAt(i);
      if (c == '%' && i + 1 < fileName.length()) {
        char next = fileName.charAt(i + 1);
        if (next == 'p' && !pid) {
          regex.append(Pattern.quote(literal.toString())).append("(\\d+)");
          literal.setLength(0);
          pid = true;
          i++;
          continue;
        }
        if (next == '%') {
          literal.append('%');
          i++;
          continue;
        }
      }
      literal.append(c);
    }
    regex.append(Pattern.quote(literal.toString()));
    return Pattern.compile(regex.toString());
  }

  /** The directories searched (tests). */
  List<Path> directories() {
    List<Path> out = new ArrayList<Path>();
    for (Location l : locations) {
      out.add(l.directory);
    }
    return out;
  }

  /**
   * The files to report at {@code nowMs}: the newest {@value #MAX_FILES} candidates of every
   * location. Never throws.
   */
  List<Candidate> candidates(long nowMs) {
    long oldest = nowMs - TimeUnit.DAYS.toMillis(MAX_AGE_DAYS);
    List<Candidate> found = new ArrayList<Candidate>();
    Set<Path> files = new LinkedHashSet<Path>();
    for (Location location : locations) {
      if (!Files.isDirectory(location.directory)) {
        continue;
      }
      int entries = 0;
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(location.directory)) {
        for (Path entry : stream) {
          if (++entries > MAX_ENTRIES_PER_DIRECTORY) {
            break;
          }
          Path fileName = entry.getFileName();
          if (fileName == null) {
            continue;
          }
          String name = fileName.toString();
          long pid = pid(location.names, name);
          if (pid < 0 || pid == currentPid) {
            continue;
          }
          Candidate c = candidate(entry, name, pid, oldest);
          if (c != null && files.add(c.path)) {
            found.add(c);
          }
        }
      } catch (IOException | RuntimeException ignored) {
        // An unreadable directory is skipped.
      }
    }
    Collections.sort(
        found,
        new Comparator<Candidate>() {
          @Override
          public int compare(Candidate a, Candidate b) {
            int c = Long.compare(b.mtimeMs, a.mtimeMs);
            return c != 0 ? c : a.name.compareTo(b.name);
          }
        });
    return found.size() > MAX_FILES ? new ArrayList<Candidate>(found.subList(0, MAX_FILES)) : found;
  }

  /** The pid in {@code name} by the first matching pattern; 0 without a pid group; -1 no match. */
  static long pid(List<Pattern> names, String name) {
    for (Pattern pattern : names) {
      Matcher m = pattern.matcher(name);
      if (m.matches()) {
        if (m.groupCount() < 1) {
          return 0;
        }
        try {
          return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
          return -1;
        }
      }
    }
    return -1;
  }

  private static Candidate candidate(Path entry, String name, long pid, long oldestMs) {
    try {
      BasicFileAttributes attributes =
          Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attributes.isRegularFile() || attributes.size() <= 0) {
        return null;
      }
      long mtime = attributes.lastModifiedTime().toMillis();
      if (mtime < oldestMs) {
        return null;
      }
      return new Candidate(entry, name, attributes.size(), mtime, pid);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /** The report of one candidate, or null when the file cannot be read. Never throws. */
  CrashReport report(Candidate c) {
    try (InputStream in =
            Files.newInputStream(c.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
      HsErrFilter.Result result = filter.filter(reader);
      return CrashReport.newBuilder()
          .setFileName(Utf8.cut(c.name, ProtocolLimits.MAX_CRASH_FILE_NAME_BYTES))
          .setFileSize(c.size)
          .setFileMtimeMs(c.mtimeMs)
          .setCrashTsMs(result.crashTsMs())
          .setPid((int) Math.max(0L, Math.min(0xFFFF_FFFFL, c.pid)))
          .setSummary(result.summary())
          .setBody(result.body())
          .setTruncated(result.truncated())
          .build();
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /** The reports of the files to report at {@code nowMs} (unreadable ones left out). */
  public List<CrashReport> scan(long nowMs) {
    List<CrashReport> out = new ArrayList<CrashReport>();
    for (Candidate c : candidates(nowMs)) {
      CrashReport r = report(c);
      if (r != null) {
        out.add(r);
      }
    }
    return out;
  }
}
