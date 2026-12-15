/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The pipelines of the host agent (docs/27 section 3.3.12, ADR-0011 C-343): the resource attribute
 * {@value #PIPELINE_ATTRIBUTE} says which collector pipeline a resource comes from, and so how the
 * server reads it. Absent or {@code host}: the host metrics, nginx and watched processes of section
 * 3.3 (unchanged). The others never reach the host converter: a top-process resource there would
 * make every watched process look absent.
 *
 * <p>Every resource also carries the settings markers {@value #SETTINGS_VERSION_ATTRIBUTE} (the
 * applied profile version, {@code 0} in local mode) and {@value #SETTINGS_MODE_ATTRIBUTE} ({@code
 * remote} or {@code local}), which the host tracker records (C-342).
 */
public final class HostPipelines {

  /** Resource attribute: the pipeline of a resource. */
  public static final String PIPELINE_ATTRIBUTE = "argos.pipeline";

  /** Resource attribute: the settings version the agent runs with. */
  public static final String SETTINGS_VERSION_ATTRIBUTE = "argos.settings.version";

  /** Resource attribute: {@code remote} or {@code local}. */
  public static final String SETTINGS_MODE_ATTRIBUTE = "argos.settings.mode";

  /** The largest settings version read (a profile's version is an {@code INTEGER}). */
  static final int MAX_SETTINGS_VERSION = Integer.MAX_VALUE;

  private static final Pattern VERSION = Pattern.compile("0|[1-9][0-9]{0,9}");

  /** A pipeline of the host agent. */
  public enum Pipeline {
    /** Host metrics, nginx stub_status and watched processes (docs/27 section 3.3.1 to 3.3.9). */
    HOST,
    /** The top processes of a host (section 3.3.12, C-343 (1)). */
    TOP,
    /** The local HTTP checks (C-343 (2)). */
    CHECK,
    /** Local custom metrics (OTLP or StatsD on 127.0.0.1, C-343 (3)). */
    CUSTOM,
    /** The collector's own telemetry (C-343 (4)). */
    SELF,
    /** A value the server does not know: dropped and counted. */
    UNKNOWN
  }

  private HostPipelines() {}

  /** The pipeline of a resource. */
  public static Pipeline of(ResourceMetrics rm) {
    return of(rm.getResource().getAttributesList());
  }

  /** The pipeline of resource attributes. */
  public static Pipeline of(List<KeyValue> attributes) {
    String p = Otlp.attribute(attributes, PIPELINE_ATTRIBUTE);
    if (p == null) {
      return Pipeline.HOST;
    }
    return switch (p) {
      case "host" -> Pipeline.HOST;
      case "top" -> Pipeline.TOP;
      case "check" -> Pipeline.CHECK;
      case "custom" -> Pipeline.CUSTOM;
      case "self" -> Pipeline.SELF;
      default -> Pipeline.UNKNOWN;
    };
  }

  /**
   * The settings markers of a host's resources: the first resource with a valid version and mode.
   *
   * @param version the settings version (0 in local mode)
   * @param mode {@code remote} or {@code local}
   */
  public record Settings(int version, String mode) {}

  /** The settings markers of one resource, or null when absent or invalid. */
  public static @Nullable Settings settings(List<KeyValue> attributes) {
    String v = Otlp.attribute(attributes, SETTINGS_VERSION_ATTRIBUTE);
    String m = Otlp.attribute(attributes, SETTINGS_MODE_ATTRIBUTE);
    if (v == null || m == null || !VERSION.matcher(v).matches()) {
      return null;
    }
    if (!m.equals("remote") && !m.equals("local")) {
      return null;
    }
    long version = Long.parseLong(v);
    if (version > MAX_SETTINGS_VERSION) {
      return null;
    }
    return new Settings((int) version, m);
  }

  /** The first valid settings markers among resources' attributes, or null. */
  public static @Nullable Settings settingsOf(List<List<KeyValue>> resources) {
    for (List<KeyValue> a : resources) {
      Settings s = settings(a);
      if (s != null) {
        return s;
      }
    }
    return null;
  }
}
