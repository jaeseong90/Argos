/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.yaml.snakeyaml.Yaml;

/**
 * A key whose default is a relative path ({@code data/...}) resolves against the working directory.
 * In the server image that is {@code /opt/argos}, owned by root and read-only for uid 10001, so the
 * Compose configuration must place every such directory on the data volume. The heap dump directory
 * ({@code argos.artifacts.dir}) shipped without it and could not be created on the first Compose
 * installation that ran it.
 */
class ContainerPathDefaultsTest {

  private static final Path COMPOSE_CONFIG =
      Path.of(System.getProperty("argos.repositoryRoot", ".."))
          .resolve("deploy/compose/config/server/application-compose.yaml");

  @Test
  @DisplayName("every relative path default of argos.* is set below /data by the Compose config")
  void relativeDefaultsAreOnTheDataVolume() throws IOException {
    Map<String, String> relative = new TreeMap<>();
    collect(ArgosProperties.class, "argos", relative);
    assertThat(relative)
        .containsKeys("argos.wal.dir", "argos.writer.dead-letter.dir", "argos.artifacts.dir");

    Map<String, Object> config;
    try (InputStream in = Files.newInputStream(COMPOSE_CONFIG)) {
      config = new Yaml().load(in);
    }
    for (Map.Entry<String, String> e : relative.entrySet()) {
      assertThat(lookup(config, e.getKey()))
          .as("%s (default %s) in %s", e.getKey(), e.getValue(), COMPOSE_CONFIG.getFileName())
          .isInstanceOf(String.class)
          .asString()
          .startsWith("/data/");
    }
  }

  /** Walks the nested records and keeps the keys whose default is a relative data/ path. */
  private static void collect(Class<?> type, String prefix, Map<String, String> out) {
    RecordComponent[] components = type.getRecordComponents();
    Constructor<?> canonical;
    try {
      canonical =
          type.getDeclaredConstructor(
              Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new));
    } catch (NoSuchMethodException e) {
      throw new AssertionError("no canonical constructor: " + type, e);
    }
    Parameter[] parameters = canonical.getParameters();
    for (int i = 0; i < components.length; i++) {
      String key = prefix + "." + kebab(components[i].getName());
      Class<?> componentType = components[i].getType();
      if (componentType.isRecord()) {
        collect(componentType, key, out);
        continue;
      }
      DefaultValue value = parameters[i].getAnnotation(DefaultValue.class);
      if (value != null && value.value().length == 1 && value.value()[0].startsWith("data/")) {
        out.put(key, value.value()[0]);
      }
    }
  }

  private static String kebab(String name) {
    return name.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
  }

  private static Object lookup(Map<String, Object> config, String key) {
    Object node = config;
    for (String part : key.split("\\.", -1)) {
      if (!(node instanceof Map<?, ?> map)) {
        return null;
      }
      node = map.get(part);
    }
    return node;
  }
}
