/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.AgentControl;
import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.TestControls;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.boot.GrpcTestInstaller;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.instrumentation.grpc.testagent.InstrumentationHolderAgent;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

/**
 * The grpc module installed, as the agent does, into the test JVM with the core's installer (once
 * per JVM, before any grpc-java builder is loaded), and a real tracer per test that keeps the ended
 * transactions. Test classes never name a grpc-java type: every library call goes through the
 * fixtures of {@code com.example.grpc}, whose signatures use JDK types only.
 */
abstract class GrpcTestSupport {
  private static GrpcTestInstaller.Result installed;
  private static AgentControl control;

  /** One dictionary for every test. */
  static final Dictionary dictionary = new Dictionary();

  final List<Transaction> ended = Collections.synchronizedList(new ArrayList<Transaction>());
  TracerImpl tracer;
  private int errorsBefore;

  /** Installs the module once per JVM; returns what the installer recorded. */
  static synchronized GrpcTestInstaller.Result installed() {
    if (installed == null) {
      Instrumentation inst = InstrumentationHolderAgent.instrumentation();
      assertThat(inst).as("-javaagent holder of build.gradle.kts").isNotNull();
      assertThat(Argos.class.getClassLoader())
          .as("bootstrap API on the boot class path, as with the agent jar")
          .isNull();
      for (String builder : new String[] {GrpcModule.CHANNEL_BUILDER, GrpcModule.SERVER_BUILDER}) {
        assertThat(loaded(inst, builder)).as("%s loaded before the install", builder).isFalse();
      }
      installed = GrpcTestInstaller.install(inst, new GrpcModule());
      control = TestControls.newControl();
    }
    return installed;
  }

  /** "lower" (grpc-java 1.36.0) or "latest" (1.85.1), from build.gradle.kts. */
  static String line() {
    return System.getProperty("argos.test.grpc.line", "lower");
  }

  private static boolean loaded(Instrumentation inst, String className) {
    for (Class<?> type : inst.getAllLoadedClasses()) {
      if (type.getName().equals(className)) {
        return true;
      }
    }
    return false;
  }

  /** Installs the module before a test class starts its servers (class setup, not test time). */
  @BeforeAll
  static void installModule() {
    installed();
  }

  @BeforeEach
  void installTracer() {
    installed();
    tracer = TracerImpl.builder().control(control).dictionary(dictionary).sink(ended::add).build();
    control.installTracer(tracer);
    control.setModuleState(GrpcModule.MODULE_ID, ModuleHealth.ENABLED);
    errorsBefore = ModuleHealth.errors(GrpcModule.MODULE_ID);
  }

  @AfterEach
  void uninstallTracer() {
    TraceContext leftover = tracer.current();
    if (leftover != null) {
      tracer.end(leftover, 0, null, null, null, System.nanoTime());
    }
    control.installTracer(null);
    assertThat(leftover).as("no transaction left bound to the test thread").isNull();
    assertThat(ModuleHealth.errors(GrpcModule.MODULE_ID))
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
    Transaction tx = find(t -> t.context() == ctx);
    if (tx == null) {
      throw new AssertionError("transaction not ended: " + ctx.txId);
    }
    return tx;
  }

  /** The first ended transaction that matches, or null. */
  Transaction find(Predicate<Transaction> filter) {
    synchronized (ended) {
      for (Transaction tx : ended) {
        if (filter.test(tx)) {
          return tx;
        }
      }
    }
    return null;
  }

  /** Ended transactions that match, once at least {@code count} did (10 s at most). */
  List<Transaction> await(Predicate<Transaction> filter, int count) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    List<Transaction> found = new ArrayList<Transaction>();
    while (System.nanoTime() < deadline) {
      found.clear();
      synchronized (ended) {
        for (Transaction tx : ended) {
          if (filter.test(tx)) {
            found.add(tx);
          }
        }
      }
      if (found.size() >= count) {
        return found;
      }
      Thread.sleep(10);
    }
    assertThat(found)
        .as("ended transactions matching within 10 s")
        .hasSizeGreaterThanOrEqualTo(count);
    return found;
  }

  /** The one ended server transaction of {@code service} in the trace of {@code client}. */
  Transaction server(String service, TraceContext client) throws InterruptedException {
    List<Transaction> found =
        await(
            t ->
                service.equals(t.context().serviceName)
                    && t.context().traceIdHi == client.traceIdHi
                    && t.context().traceIdLo == client.traceIdLo,
            1);
    assertThat(found).as("server transactions of %s", service).hasSize(1);
    return found.get(0);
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

  /** {@code 00-<trace id>-<span id>-01} of {@code ctx}. */
  static String traceparentOf(TraceContext ctx) {
    return String.format("00-%016x%016x-%016x-01", ctx.traceIdHi, ctx.traceIdLo, ctx.spanId);
  }
}
