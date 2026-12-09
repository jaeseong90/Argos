/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.Oid;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * The trap definitions in effect (docs/24 section 8.5): the built-in files of {@code ndm/traps} in
 * the server jar, then the operator's files of {@code argos.ndm.trap-dir}, whose definitions
 * replace built-in ones of the same OID. A file that does not parse is skipped whole and named in
 * {@link #errors()}; a second definition of an OID in the same source is skipped and named too.
 */
public final class TrapCatalog {

  /** The classpath pattern of the built-in files. */
  public static final String BUILTIN_PATTERN = "classpath*:ndm/traps/*.yaml";

  /** Files read from the operator's directory at most. */
  public static final int MAX_OPERATOR_FILES = 200;

  /** Standard varbinds every notification may carry (names for the varbind table). */
  private static final Map<Oid, String> STANDARD_NAMES =
      Map.of(
          Oid.parse("1.3.6.1.2.1.1.3.0"), "sysUpTime",
          Oid.parse("1.3.6.1.6.3.1.1.4.1.0"), "snmpTrapOID",
          Oid.parse("1.3.6.1.6.3.18.1.3.0"), "snmpTrapAddress",
          Oid.parse("1.3.6.1.6.3.18.1.4.0"), "snmpTrapCommunity",
          Oid.parse("1.3.6.1.6.3.1.1.4.3.0"), "snmpTrapEnterprise");

  private static final TrapCatalog EMPTY = new TrapCatalog(Map.of(), List.of(), 0);

  private final Map<Oid, TrapDefinition> byOid;
  private final List<String> errors;
  private final int operatorDefinitions;

  private TrapCatalog(
      Map<Oid, TrapDefinition> byOid, List<String> errors, int operatorDefinitions) {
    this.byOid = Map.copyOf(byOid);
    this.errors = List.copyOf(errors);
    this.operatorDefinitions = operatorDefinitions;
  }

  /** No definitions. */
  public static TrapCatalog empty() {
    return EMPTY;
  }

  /** The built-in definitions only. */
  public static TrapCatalog builtin() {
    return load(null);
  }

  /** The built-in definitions and those of {@code operatorDir} (absent or unreadable: none). */
  public static TrapCatalog load(@Nullable Path operatorDir) {
    List<String> errors = new ArrayList<>();
    Map<Oid, TrapDefinition> map = new HashMap<>();
    for (Map.Entry<String, String> f : builtinFiles(errors)) {
      add(map, parse(f.getKey(), f.getValue(), errors), "built-in " + f.getKey(), errors);
    }
    int operator = 0;
    if (operatorDir != null) {
      Map<Oid, TrapDefinition> own = new HashMap<>();
      for (Map.Entry<String, String> f : operatorFiles(operatorDir, errors)) {
        add(own, parse(f.getKey(), f.getValue(), errors), f.getKey(), errors);
      }
      operator = own.size();
      map.putAll(own);
    }
    return new TrapCatalog(map, errors, operator);
  }

  /** The definition of a notification OID, or null. */
  public @Nullable TrapDefinition find(Oid trapOid) {
    return byOid.get(trapOid);
  }

  /** The name of a received varbind OID: the trap's definition first, then the standard names. */
  public static @Nullable String varbindName(@Nullable TrapDefinition definition, Oid varbind) {
    if (definition != null) {
      TrapDefinition.VarbindDefinition v = definition.varbind(varbind);
      if (v != null) {
        return v.name();
      }
    }
    return STANDARD_NAMES.get(varbind);
  }

  /** Every definition. */
  public Collection<TrapDefinition> all() {
    return byOid.values();
  }

  /** Definitions in effect. */
  public int size() {
    return byOid.size();
  }

  /** Definitions taken from the operator's directory. */
  public int operatorDefinitions() {
    return operatorDefinitions;
  }

  /** Files or definitions skipped, one line each (file, place, reason; no values). */
  public List<String> errors() {
    return errors;
  }

  private static @Nullable TrapDefinitionFile parse(String name, String text, List<String> errors) {
    try {
      return TrapDefinitionParser.parse(name, text);
    } catch (TrapDefinitionParser.InvalidTrapFileException e) {
      errors.add(e.getMessage());
      return null;
    }
  }

  private static void add(
      Map<Oid, TrapDefinition> map,
      @Nullable TrapDefinitionFile file,
      String where,
      List<String> errors) {
    if (file == null) {
      return;
    }
    for (TrapDefinition d : file.traps()) {
      TrapDefinition before = map.putIfAbsent(d.oid(), d);
      if (before != null) {
        errors.add(where + ": oid " + d.oid() + " is already defined in group " + before.group());
      }
    }
  }

  private static List<Map.Entry<String, String>> builtinFiles(List<String> errors) {
    List<Map.Entry<String, String>> out = new ArrayList<>();
    try {
      Resource[] resources =
          new PathMatchingResourcePatternResolver().getResources(BUILTIN_PATTERN);
      Arrays.sort(resources, Comparator.comparing(r -> String.valueOf(r.getFilename())));
      for (Resource r : resources) {
        String name = String.valueOf(r.getFilename());
        try (InputStream in = r.getInputStream()) {
          byte[] bytes = in.readNBytes(TrapDefinitionParser.MAX_FILE_BYTES + 1);
          out.add(Map.entry(name, new String(bytes, StandardCharsets.UTF_8)));
        }
      }
    } catch (IOException e) {
      errors.add(
          "built-in trap definitions: cannot be read (" + e.getClass().getSimpleName() + ")");
    }
    return out;
  }

  private static List<Map.Entry<String, String>> operatorFiles(Path dir, List<String> errors) {
    List<Map.Entry<String, String>> out = new ArrayList<>();
    if (!Files.isDirectory(dir)) {
      return out;
    }
    List<Path> files = new ArrayList<>();
    try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.{yaml,yml}")) {
      for (Path p : s) {
        if (Files.isRegularFile(p)) {
          files.add(p);
        }
      }
    } catch (IOException e) {
      errors.add("trap directory: cannot be listed (" + e.getClass().getSimpleName() + ")");
      return out;
    }
    files.sort(Comparator.comparing(p -> String.valueOf(p.getFileName())));
    if (files.size() > MAX_OPERATOR_FILES) {
      errors.add("trap directory: only the first " + MAX_OPERATOR_FILES + " files are read");
      files = files.subList(0, MAX_OPERATOR_FILES);
    }
    for (Path p : files) {
      String name = String.valueOf(p.getFileName());
      try {
        if (Files.size(p) > TrapDefinitionParser.MAX_FILE_BYTES) {
          errors.add(name + ": file larger than 1 MiB");
          continue;
        }
        out.add(Map.entry(name, Files.readString(p, StandardCharsets.UTF_8)));
      } catch (IOException e) {
        errors.add(name + ": cannot be read (" + e.getClass().getSimpleName() + ")");
      }
    }
    return out;
  }

  /** The newest modification time of the operator's files (change detection), or 0. */
  public static long operatorStamp(@Nullable Path dir) {
    if (dir == null || !Files.isDirectory(dir)) {
      return 0;
    }
    long stamp = 1;
    try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.{yaml,yml}")) {
      for (Path p : s) {
        // A sum: independent of the listing order.
        stamp +=
            31L * String.valueOf(p.getFileName()).hashCode()
                + 17L * Files.getLastModifiedTime(p).toMillis()
                + Files.size(p);
      }
    } catch (IOException e) {
      return -1;
    }
    return stamp;
  }
}
