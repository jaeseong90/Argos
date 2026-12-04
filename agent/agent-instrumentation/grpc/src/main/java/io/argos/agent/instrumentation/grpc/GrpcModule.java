/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static net.bytebuddy.matcher.ElementMatchers.declaresField;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Arrays;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * gRPC, grpc-java (ADR-0010 C-281 (3)):
 *
 * <ul>
 *   <li>Client: at the entry of {@code ManagedChannelImplBuilder.build()} (every channel builder of
 *       grpc-java delegates to it: Netty, Netty shaded, OkHttp, in-process) the agent's {@code
 *       ClientInterceptor} is added once per builder ({@link GrpcChannelBuildAdvice}, {@link
 *       GrpcClientHelper}). Each call is one external-call step and statistic of {@code
 *       grpc://<authority>} with the full method name as its operation, the propagation headers in
 *       the call's {@code Metadata}, closed when the call closes on whatever thread.
 *   <li>Server: at the entry of {@code ServerImplBuilder.build()} the agent's {@code
 *       ServerInterceptor} is added once per builder, outermost ({@link GrpcServerBuildAdvice},
 *       {@link GrpcServerHelper}). Each call is one HTTP transaction {@code GRPC
 *       /pkg.Service/Method} from the start of the call to its close or cancellation, bound to the
 *       threads of the call's listener callbacks.
 * </ul>
 *
 * <p>The agent ships its own gRPC relocated below {@code io.argos.agent.shaded} for its transport;
 * that copy is never instrumented (the agent's packages and loader are ignored, and the names below
 * are the application's {@code io.grpc}). Shadow relocates every {@code io.grpc} reference of the
 * agent jar, this module's included (C-23); agent-dist restores the module's class names,
 * descriptors and string constants after relocation ({@code restoreAppLibraryReferences}, checked
 * by {@code checkAppLibraryReferences}), so its helpers link against the application's gRPC.
 */
public final class GrpcModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.GRPC;

  /**
   * The application's gRPC package. Shadow relocates this literal with every {@code io.grpc}
   * reference of the module; agent-dist puts it back (stage 1b, ADR-0010 C-281 (3)), and
   * checkOwnRelocatedLiterals and checkAppLibraryReferences fail a jar where it stayed relocated.
   */
  static final String IO_GRPC = "io.grpc.";

  /** The channel builder every grpc-java channel builder delegates to (1.36 and later). */
  static final String CHANNEL_BUILDER = IO_GRPC + "internal.ManagedChannelImplBuilder";

  /** The server builder every grpc-java server builder delegates to (1.36 and later). */
  static final String SERVER_BUILDER = IO_GRPC + "internal.ServerImplBuilder";

  /** The interceptor list field both builders declare (and their forwarding front ends do not). */
  static final String INTERCEPTORS_FIELD = "interceptors";

  @Override
  public String id() {
    return "grpc";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  /** A loader that sees grpc-api and grpc-core 1.36 or later. */
  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(
        IO_GRPC + "ClientInterceptor",
        IO_GRPC + "ServerInterceptor",
        IO_GRPC + "ForwardingClientCallListener$SimpleForwardingClientCallListener",
        IO_GRPC + "ForwardingServerCallListener$SimpleForwardingServerCallListener",
        IO_GRPC + "Contexts",
        CHANNEL_BUILDER,
        SERVER_BUILDER);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Arrays.<TypeInstrumentation>asList(
        new Builder(CHANNEL_BUILDER, GrpcChannelBuildAdvice.class.getName()),
        new Builder(SERVER_BUILDER, GrpcServerBuildAdvice.class.getName()));
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(
        GrpcModule.class,
        "GrpcStatusHelper",
        "GrpcClientListenerHelper",
        "GrpcClientCallHelper",
        "GrpcClientHelper",
        "GrpcServerCallHelper",
        "GrpcServerListenerHelper",
        "GrpcServerHelper");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {"io.grpc:grpc-core 1.36-1.85 (tested 1.36.0, 1.85.1)"};
  }

  /** The builder class itself, only while it declares the interceptor list. */
  static ElementMatcher.Junction<TypeDescription> builderType(String name) {
    return named(name).and(declaresField(named(INTERCEPTORS_FIELD)));
  }

  /** {@code build()}. */
  static ElementMatcher.Junction<MethodDescription> build() {
    return named("build").and(takesArguments(0)).and(not(isAbstract()));
  }

  /** One builder class and the advice of its {@code build()}. */
  static final class Builder implements TypeInstrumentation {
    private final String type;
    private final String advice;

    Builder(String type, String advice) {
      this.type = type;
      this.advice = advice;
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return builderType(type);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(build(), advice);
    }

    @Override
    public String toString() {
      return "grpc(" + type.substring(type.lastIndexOf('.') + 1) + ".build)";
    }
  }
}
