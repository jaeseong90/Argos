/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.micrometer;

import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.named;

import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Collections;
import java.util.List;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * The application's Micrometer meters (ADR-0010 C-279 A (4)): the constructor of {@code
 * io.micrometer.core.instrument.MeterRegistry}, the abstract base of every registry, hands each new
 * registry to the core ({@link MeterRegistryAdvice}). The core's {@code MicrometerRegistry} reads
 * the meters once per metric collection on {@code argos-metrics}, through the public methods of
 * Micrometer's interfaces, and sends them as {@code app_} series: never in advice, never on an
 * application thread. No helper and no library type: the advice passes the registry as an {@code
 * Object}.
 */
public final class MicrometerModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.MICROMETER;

  static final String METER_REGISTRY = "io.micrometer.core.instrument.MeterRegistry";

  @Override
  public String id() {
    return "micrometer";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(METER_REGISTRY, "io.micrometer.core.instrument.Meter");
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Collections.<TypeInstrumentation>singletonList(
        new TypeInstrumentation() {
          @Override
          public ElementMatcher<TypeDescription> typeMatcher() {
            return named(METER_REGISTRY);
          }

          @Override
          public void transform(TypeTransformer transformer) {
            transformer.applyAdvice(isConstructor(), MeterRegistryAdvice.class.getName());
          }

          @Override
          public String toString() {
            return "micrometer(MeterRegistry.<init>)";
          }
        });
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {"io.micrometer:micrometer-core 1.9-1.17 (tested 1.9.17, 1.17.2)"};
  }
}
