/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Source rules of the device profiles (docs/24 section 4.4, ADR-0011 C-307 (13); T-SV-351): no MIB
 * module text anywhere in the repository, SPDX and attribution headers on every profile and trap
 * definition file, and SNMP recordings only in the self-generated recordings folder.
 */
class ProfileSourcesTest {

  /**
   * The opening line of an SMI module ({@code IF-MIB DEFINITIONS ::= BEGIN}). Prose that mentions
   * the phrase (in backticks, in a sentence) does not start a line with a module name.
   */
  private static final Pattern MIB_MODULE =
      Pattern.compile("(?m)^\\s*([A-Z][A-Za-z0-9-]*)\\s+DEFINITIONS\\s*::=\\s*BEGIN\\b");

  /**
   * Modules Argos writes itself are allowed: name {@code ARGOS-...} in a file under the project's
   * licence (the alert channel's notifications, ADR-0011 C-317). Vendor MIB text is not.
   */
  private static final Pattern ARGOS_MODULE = Pattern.compile("ARGOS-[A-Z0-9-]+");

  private static final String SPDX = "SPDX-License-Identifier: Apache-2.0";

  /** Directories that hold outputs, dependencies or tool state, not repository content. */
  private static final Set<String> SKIPPED =
      Set.of(
          ".git",
          ".gradle",
          ".kotlin",
          ".idea",
          ".vscode",
          ".claude",
          "build",
          "node_modules",
          "dist",
          "out",
          "bin",
          "coverage",
          "test-results",
          "playwright-report",
          ".stack");

  /** Files larger than this are binary artifacts, not MIB text. */
  private static final long MAX_SCANNED_BYTES = 8L << 20;

  @Test
  @DisplayName(
      "T-SV-351a the repository holds no vendor MIB module text (no line opening a <MODULE>"
          + " DEFINITIONS ::= BEGIN block other than Argos's own ARGOS-* modules under Apache-2.0)"
          + " and no .mib or .my file")
  void noMibModuleText() throws IOException {
    List<String> hits = new ArrayList<>();
    Path root = BuiltinProfileFiles.repositoryRoot();
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            Path name = dir.getFileName();
            return name != null && !dir.equals(root) && SKIPPED.contains(name.toString())
                ? FileVisitResult.SKIP_SUBTREE
                : FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            if (name.endsWith(".mib") || name.endsWith(".my")) {
              hits.add(root.relativize(file) + " (MIB file name)");
            } else if (attrs.isRegularFile() && attrs.size() <= MAX_SCANNED_BYTES) {
              String text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
              if (text.contains("DEFINITIONS")) {
                java.util.regex.Matcher m = MIB_MODULE.matcher(text);
                while (m.find()) {
                  boolean own = ARGOS_MODULE.matcher(m.group(1)).matches() && text.contains(SPDX);
                  if (!own) {
                    hits.add(root.relativize(file) + " (" + m.group(1) + ")");
                  }
                }
              }
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException e) {
            return FileVisitResult.CONTINUE;
          }
        });
    assertThat(hits).as("files with MIB module text").isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-351b every built-in profile and trap definition file opens with the SPDX Apache-2.0"
          + " header and a 'Sources:' attribution line, and says it carries numeric OIDs only")
  void profileAndTrapFilesCarryHeaders() {
    List<Path> files = new ArrayList<>(BuiltinProfileFiles.profileFiles());
    files.addAll(BuiltinProfileFiles.trapFiles());
    assertThat(BuiltinProfileFiles.trapFiles()).isNotEmpty();
    for (Path f : files) {
      String text = BuiltinProfileFiles.read(f);
      List<String> lines = text.lines().limit(8).toList();
      assertThat(lines.get(0)).as(f.toString()).isEqualTo("# SPDX-License-Identifier: Apache-2.0");
      assertThat(lines).as(f + " attribution").anyMatch(l -> l.startsWith("# Sources: "));
      assertThat(text).as(f.toString()).contains("Numeric OIDs only").contains("No MIB text");
    }
  }

  @Test
  @DisplayName(
      "T-SV-351b SNMP recordings exist only in test/ndm/recordings (self-generated); no imported"
          + " recording elsewhere in the repository")
  void recordingsOnlyInTheSelfGeneratedFolder() throws IOException {
    Path root = BuiltinProfileFiles.repositoryRoot();
    Path allowed = root.resolve("test/ndm/recordings");
    List<String> elsewhere = new ArrayList<>();
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            Path name = dir.getFileName();
            return name != null && !dir.equals(root) && SKIPPED.contains(name.toString())
                ? FileVisitResult.SKIP_SUBTREE
                : FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            String name = file.getFileName().toString();
            boolean recording =
                name.endsWith(".snmprec")
                    || name.endsWith(".snmprec.bz2")
                    || name.endsWith(".snmpwalk")
                    || name.endsWith(".sapwalk");
            if (recording && !file.getParent().equals(allowed)) {
              elsewhere.add(root.relativize(file).toString());
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException e) {
            return FileVisitResult.CONTINUE;
          }
        });
    assertThat(elsewhere).isEmpty();
  }
}
