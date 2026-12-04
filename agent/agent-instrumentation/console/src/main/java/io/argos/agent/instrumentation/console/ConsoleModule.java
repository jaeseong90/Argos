/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.console;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Collections;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Standard output capture of log collection (ADR-0010 C-280 (11), 10 §6.9.3): the entry of {@code
 * java.io.PrintStream.write(byte[], int, int)} and {@code write(int)} hands the bytes to the core
 * ({@code Tracer.consoleWrite}). Every text a {@code PrintStream} prints ({@code print}, {@code
 * println}, {@code printf}, {@code printStackTrace}) reaches the stream's own {@code write(byte[],
 * int, int)} through its encoder; {@code write(byte[])} and {@code writeBytes} of newer JDKs call
 * it too.
 *
 * <p>The core keeps the bytes only for the {@code System.out} and {@code System.err} the JVM had
 * when the agent started, and only with {@code logs.enabled} and {@code logs.capture-stdout} on:
 * every other {@code PrintStream} costs one identity check. The agent never replaces the
 * application's streams ({@code System.setOut}) and never writes to them; agent threads are skipped
 * ({@code Argos.skip}). A JDK class: on the core's JDK allow-list, retransformed at premain,
 * bootstrap API only (no helper, 10 §5.4).
 */
public final class ConsoleModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.CONSOLE;

  static final String PRINT_STREAM = "java.io.PrintStream";

  @Override
  public String id() {
    return "console";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(PRINT_STREAM);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Collections.<TypeInstrumentation>singletonList(
        new TypeInstrumentation() {
          @Override
          public ElementMatcher<TypeDescription> typeMatcher() {
            return named(PRINT_STREAM);
          }

          @Override
          public void transform(TypeTransformer transformer) {
            transformer.applyAdvice(writeBytes(), PrintStreamWriteAdvice.class.getName());
            transformer.applyAdvice(writeByte(), PrintStreamWriteByteAdvice.class.getName());
          }

          @Override
          public String toString() {
            return "console(PrintStream.write)";
          }
        });
  }

  /** {@code write(byte[], int, int)}. */
  static ElementMatcher.Junction<MethodDescription> writeBytes() {
    return named("write")
        .and(takesArguments(3))
        .and(takesArgument(0, byte[].class))
        .and(takesArgument(1, int.class))
        .and(takesArgument(2, int.class));
  }

  /** {@code write(int)}. */
  static ElementMatcher.Junction<MethodDescription> writeByte() {
    return named("write").and(takesArguments(1)).and(takesArgument(0, int.class));
  }

  @Override
  public List<String> helperClassNames() {
    return Collections.emptyList();
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {"java.io.PrintStream of JDK 8 to 25 (tested 8, 11, 17, 21, 25)"};
  }
}
