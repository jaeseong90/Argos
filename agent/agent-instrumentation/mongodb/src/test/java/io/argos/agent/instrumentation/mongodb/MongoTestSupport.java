/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.AgentControl;
import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.TestControls;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.boot.MongoTestInstaller;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.instrumentation.mongodb.testagent.InstrumentationHolderAgent;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/**
 * The mongodb module installed, as the agent does, into the test JVM with the core's installer
 * (once per JVM, before any driver class is loaded), and a real tracer per test that keeps the
 * ended transactions. Test classes never name a driver type: every library call goes through the
 * fixtures of {@code com.example.mongodb}, whose signatures use JDK types only.
 */
abstract class MongoTestSupport {
  private static MongoTestInstaller.Result installed;
  private static AgentControl control;

  /** One dictionary for every test: host ids are taken when a connection opens. */
  static final Dictionary dictionary = new Dictionary();

  final List<Transaction> ended = Collections.synchronizedList(new ArrayList<Transaction>());
  TracerImpl tracer;
  private int errorsBefore;

  /** The agent control of the test JVM (module states). */
  static AgentControl control() {
    return control;
  }

  /** Installs the module once per JVM; returns what the installer recorded. */
  static synchronized MongoTestInstaller.Result installed() {
    if (installed == null) {
      Instrumentation inst = InstrumentationHolderAgent.instrumentation();
      assertThat(inst).as("-javaagent holder of build.gradle.kts").isNotNull();
      assertThat(Argos.class.getClassLoader())
          .as("bootstrap API on the boot class path, as with the agent jar")
          .isNull();
      for (String library :
          new String[] {"com.mongodb.MongoClientSettings", MongoModule.SETTINGS_BUILDER}) {
        assertThat(loaded(inst, library)).as("%s loaded before the install", library).isFalse();
      }
      installed = MongoTestInstaller.install(inst, new MongoModule());
      control = TestControls.newControl();
    }
    return installed;
  }

  private static boolean loaded(Instrumentation inst, String className) {
    for (Class<?> type : inst.getAllLoadedClasses()) {
      if (type.getName().equals(className)) {
        return true;
      }
    }
    return false;
  }

  @BeforeEach
  void installTracer() {
    installed();
    tracer = TracerImpl.builder().control(control).dictionary(dictionary).sink(ended::add).build();
    control.installTracer(tracer);
    control.setModuleState(MongoModule.MODULE_ID, ModuleHealth.ENABLED);
    errorsBefore = ModuleHealth.errors(MongoModule.MODULE_ID);
  }

  @AfterEach
  void uninstallTracer() {
    TraceContext leftover = tracer.current();
    if (leftover != null) {
      tracer.end(leftover, 0, null, null, null, System.nanoTime());
    }
    control.installTracer(null);
    assertThat(leftover).as("no transaction left bound to the test thread").isNull();
    assertThat(ModuleHealth.errors(MongoModule.MODULE_ID))
        .as("advice and helper errors (suppressed exceptions)")
        .isEqualTo(errorsBefore);
    assertThat(installed.errors).as("transformation errors").isEmpty();
  }

  /** Begins an HTTP transaction on the test thread. */
  TraceContext beginHttp(String name) {
    TraceContext ctx = tracer.begin(Kind.HTTP, name, System.nanoTime());
    assertThat(ctx).isNotNull();
    return ctx;
  }

  /** Ends {@code ctx} and returns its finished transaction. */
  Transaction end(TraceContext ctx) {
    tracer.end(ctx, 200, null, null, null, System.nanoTime());
    synchronized (ended) {
      for (Transaction tx : ended) {
        if (tx.context() == ctx) {
          return tx;
        }
      }
    }
    throw new AssertionError("transaction not ended: " + ctx.txId);
  }

  /** Indexes of the recorded steps of {@code type} in {@code tx}. */
  static List<Integer> stepsOf(Transaction tx, int type) {
    StepBuffer steps = tx.steps();
    List<Integer> result = new ArrayList<Integer>();
    for (int seq = 0; seq < steps.size(); seq++) {
      if (steps.type(seq) == type) {
        result.add(seq);
      }
    }
    return result;
  }
}
