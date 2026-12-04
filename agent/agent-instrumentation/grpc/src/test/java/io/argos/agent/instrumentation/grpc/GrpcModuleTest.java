/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-084h: GrpcModule identity, helpers, witness and the matchers on the real grpc-java class
 * files (described with a type pool, nothing loaded): the builders that hold the interceptor lists,
 * never their forwarding front ends or the agent's relocated copy.
 */
@Tag("req:F-A37")
class GrpcModuleTest {
  private final GrpcModule module = new GrpcModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  @Test
  @DisplayName("T-AG-084h identity: id grpc, module id 25, seven helpers in dependency order")
  void identity() {
    assertThat(module.id()).isEqualTo("grpc");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.GRPC).isEqualTo(25);
    assertThat(module.helperClassNames())
        .containsExactly(
            GrpcStatusHelper.class.getName(),
            GrpcClientListenerHelper.class.getName(),
            GrpcClientCallHelper.class.getName(),
            GrpcClientHelper.class.getName(),
            GrpcServerCallHelper.class.getName(),
            GrpcServerListenerHelper.class.getName(),
            GrpcServerHelper.class.getName());
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(1);
    assertThat(GrpcModule.IO_GRPC).isEqualTo("io.grpc.");
  }

  @Test
  @DisplayName("T-AG-084h witness: a loader that sees grpc-api and grpc-core, not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "T-AG-084h matchers: build() of ManagedChannelImplBuilder and ServerImplBuilder (the classes"
          + " that declare the interceptor lists); not the forwarding builders, not a relocated copy")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(2);
    TypeDescription channel = pool.describe(GrpcModule.CHANNEL_BUILDER).resolve();
    TypeDescription server = pool.describe(GrpcModule.SERVER_BUILDER).resolve();
    assertThat(rules.get(0).typeMatcher().matches(channel)).isTrue();
    assertThat(rules.get(0).typeMatcher().matches(server)).isFalse();
    assertThat(rules.get(1).typeMatcher().matches(server)).isTrue();
    assertThat(matching(channel, GrpcModule.build())).hasSize(1);
    assertThat(matching(server, GrpcModule.build())).hasSize(1);

    // Forwarding front ends of the builders: no interceptor list, never matched.
    for (String forwarding :
        new String[] {
          "io.grpc.inprocess.InProcessChannelBuilder",
          "io.grpc.inprocess.InProcessServerBuilder",
          "io.grpc.internal.AbstractManagedChannelImplBuilder",
          "io.grpc.internal.AbstractServerImplBuilder",
          "io.grpc.ForwardingChannelBuilder"
        }) {
      TypePool.Resolution resolution = pool.describe(forwarding);
      if (resolution.isResolved()) {
        assertThat(rules.get(0).typeMatcher().matches(resolution.resolve()))
            .as("%s", forwarding)
            .isFalse();
        assertThat(rules.get(1).typeMatcher().matches(resolution.resolve()))
            .as("%s", forwarding)
            .isFalse();
      }
    }
    // The agent's own relocated gRPC has other names: the name matchers never see it.
    assertThat(GrpcModule.builderType(GrpcModule.CHANNEL_BUILDER).toString())
        .contains("io.grpc.internal.ManagedChannelImplBuilder")
        .doesNotContain("shaded");
  }

  private static List<String> matching(
      TypeDescription type, ElementMatcher<? super MethodDescription> matcher) {
    List<String> out = new ArrayList<String>();
    for (MethodDescription m : type.getDeclaredMethods()) {
      if (matcher.matches(m)) {
        out.add(m.toString());
      }
    }
    return out;
  }
}
