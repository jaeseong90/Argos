/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * Loads the profiles (docs/24 section 4.5): the built-in ones of {@code ndm/profiles/**} in the
 * server jar and the operator's {@code argos.ndm.profile-dir}, plus the vendor table {@code
 * ndm/vendors.yaml}. A file over 1 MiB or past the 500th is reported and skipped. Reload replaces
 * the catalog atomically (audit {@code NDM_PROFILE_RELOADED}).
 */
public final class ProfileService {

  private static final Logger LOG = LoggerFactory.getLogger(ProfileService.class);

  private final Path userDir;
  private final AuditService audit;
  private volatile ProfileCatalog catalog = ProfileCatalog.empty();
  private volatile VendorTable vendors = VendorTable.empty();

  /** A service; call {@link #load()} once. */
  public ProfileService(Path userDir, AuditService audit) {
    this.userDir = userDir;
    this.audit = audit;
  }

  /** The current catalog. */
  public ProfileCatalog catalog() {
    return catalog;
  }

  /** The vendor table. */
  public VendorTable vendors() {
    return vendors;
  }

  /** Loads the built-in and user profiles and the vendor table. */
  public synchronized ProfileCatalog load() {
    List<ProfileCatalog.Input> inputs = new ArrayList<>();
    List<ProfileCatalog.Problem> early = new ArrayList<>();
    PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
    try {
      Resource[] builtins = resolver.getResources("classpath*:ndm/profiles/**/*.yaml");
      for (Resource r : builtins) {
        String name = name(r);
        try (InputStream in = r.getInputStream()) {
          byte[] b = in.readNBytes(ProfileParser.MAX_FILE_BYTES + 1);
          if (b.length > ProfileParser.MAX_FILE_BYTES) {
            early.add(
                new ProfileCatalog.Problem(
                    ProfileDefinition.Origin.BUILTIN,
                    name,
                    null,
                    List.of("file: larger than 1 MiB")));
            continue;
          }
          inputs.add(
              new ProfileCatalog.Input(
                  ProfileDefinition.Origin.BUILTIN, name, new String(b, StandardCharsets.UTF_8)));
        }
      }
      Resource vt = resolver.getResource("classpath:ndm/vendors.yaml");
      if (vt.exists()) {
        try (InputStream in = vt.getInputStream()) {
          VendorTable v =
              VendorTable.parse(new String(in.readNBytes(1 << 20), StandardCharsets.UTF_8));
          for (String e : v.errors()) {
            LOG.warn("ndm/vendors.yaml: {}", e);
          }
          vendors = v;
        }
      }
    } catch (IOException e) {
      LOG.warn("Reading the built-in network profiles failed: {}", e.getClass().getSimpleName());
    }
    if (Files.isDirectory(userDir)) {
      try (Stream<Path> files = Files.walk(userDir, 4)) {
        for (Path f : files.filter(p -> p.toString().endsWith(".yaml")).sorted().toList()) {
          String name = userDir.relativize(f).toString().replace('\\', '/');
          if (Files.size(f) > ProfileParser.MAX_FILE_BYTES) {
            early.add(
                new ProfileCatalog.Problem(
                    ProfileDefinition.Origin.USER, name, null, List.of("file: larger than 1 MiB")));
            continue;
          }
          inputs.add(
              new ProfileCatalog.Input(
                  ProfileDefinition.Origin.USER,
                  name,
                  Files.readString(f, StandardCharsets.UTF_8)));
        }
      } catch (IOException | RuntimeException e) {
        LOG.warn("Reading the network profile directory failed: {}", e.getClass().getSimpleName());
      }
    }
    ProfileCatalog built = ProfileCatalog.build(inputs, early);
    for (ProfileCatalog.Problem p : built.problems()) {
      LOG.warn(
          "Network profile file {} ({}) skipped: {} error(s)",
          p.file(),
          p.origin().key(),
          p.errors().size());
    }
    catalog = built;
    return built;
  }

  /** Reloads and audits. */
  public ProfileCatalog reload(Actor actor) {
    ProfileCatalog c = load();
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("profiles", c.entries().size());
    after.put("files_with_errors", c.problems().size());
    audit.record(
        AuditEvent.NDM_PROFILE_RELOADED, actor, Target.none(), AuditResult.success(), null, after);
    return c;
  }

  private static String name(Resource r) {
    try {
      String url = r.getURL().toString();
      int i = url.lastIndexOf("ndm/profiles/");
      return i < 0 ? String.valueOf(r.getFilename()) : url.substring(i + "ndm/profiles/".length());
    } catch (IOException e) {
      return String.valueOf(r.getFilename());
    }
  }
}
