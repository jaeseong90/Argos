/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The built-in device profiles of the source tree (docs/24 section 4.3) for the profile tests: the
 * files of {@code server/src/main/resources/ndm/profiles}, the vendor table and the trap
 * definitions, read from the repository (the source of truth; the server jar packs the same files).
 */
public final class BuiltinProfileFiles {

  /** The 12 standard profiles of docs/24 section 4.3. */
  public static final List<String> STANDARD =
      List.of(
          "base",
          "if-mib",
          "ip-mib",
          "host-resources",
          "ucd",
          "entity",
          "entity-sensor",
          "bgp4",
          "ups-mib",
          "lldp",
          "cdp",
          "generic");

  /** The 19 vendor profiles of docs/24 section 4.3. */
  public static final List<String> VENDOR =
      List.of(
          "cisco-ios",
          "cisco-nxos",
          "cisco-asa",
          "juniper-junos",
          "arista-eos",
          "hpe-aruba-os-switch",
          "hpe-aos-cx",
          "aruba-controller",
          "hpe-comware",
          "fortinet-fortigate",
          "paloalto-panos",
          "checkpoint-gaia",
          "f5-bigip",
          "dell-idrac",
          "dell-os10",
          "synology-dsm",
          "apc-ups",
          "printer",
          "dasan");

  private BuiltinProfileFiles() {}

  /** Every built-in profile name, standard first. */
  public static List<String> all() {
    List<String> out = new ArrayList<>(STANDARD);
    out.addAll(VENDOR);
    return out;
  }

  /** The repository root (the build passes it; a run from the IDE starts in {@code server/}). */
  public static Path repositoryRoot() {
    String p = System.getProperty("argos.repositoryRoot");
    return (p != null ? Path.of(p) : Path.of("..")).toAbsolutePath().normalize();
  }

  /** {@code server/src/main/resources/ndm}. */
  public static Path ndmResources() {
    return repositoryRoot().resolve("server/src/main/resources/ndm");
  }

  /** The profile files, in name order. */
  public static List<Path> profileFiles() {
    return yamlFiles(ndmResources().resolve("profiles"));
  }

  /** The trap definition files, in name order. */
  public static List<Path> trapFiles() {
    return yamlFiles(ndmResources().resolve("traps"));
  }

  /** The catalog inputs of every profile file. */
  public static List<ProfileCatalog.Input> inputs() {
    List<ProfileCatalog.Input> out = new ArrayList<>();
    Path dir = ndmResources().resolve("profiles");
    for (Path f : profileFiles()) {
      out.add(
          new ProfileCatalog.Input(
              ProfileDefinition.Origin.BUILTIN,
              dir.relativize(f).toString().replace('\\', '/'),
              read(f)));
    }
    return out;
  }

  /** The catalog of the built-in profiles. */
  public static ProfileCatalog catalog() {
    return ProfileCatalog.build(inputs());
  }

  /** The vendor table text. */
  public static String vendors() {
    return read(ndmResources().resolve("vendors.yaml"));
  }

  /** A file as UTF-8 text. */
  public static String read(Path file) {
    try {
      return Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static List<Path> yamlFiles(Path dir) {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".yaml")).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
