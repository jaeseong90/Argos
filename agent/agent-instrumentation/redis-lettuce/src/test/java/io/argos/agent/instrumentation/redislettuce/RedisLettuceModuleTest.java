/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * RedisLettuceModule: identity, helpers, witness and the matchers on the real Lettuce class files
 * (described with a type pool: no Lettuce class is loaded here, the advice tests need them loaded
 * after the install).
 */
class RedisLettuceModuleTest {
  private final RedisLettuceModule module = new RedisLettuceModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("redis-lettuce");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.REDIS_LETTUCE);
    assertThat(module.helperClassNames()).containsExactly(LettuceHelper.class.getName());
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(1);
  }

  @Test
  @DisplayName("witness: a loader that sees Lettuce, not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "matchers: connectStatefulAsync of RedisClient and RedisClusterClient,"
          + " AbstractRedisAsyncCommands.dispatch(RedisCommand), AsyncCommand completion; this"
          + " Lettuce version declares each of them")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(3);
    TypeDescription client = pool.describe("io.lettuce.core.RedisClient").resolve();
    TypeDescription cluster = pool.describe("io.lettuce.core.cluster.RedisClusterClient").resolve();
    TypeDescription commands = pool.describe(RedisLettuceModule.ASYNC_COMMANDS).resolve();
    TypeDescription command = pool.describe(RedisLettuceModule.ASYNC_COMMAND).resolve();
    assertThat(rules.get(0).typeMatcher().matches(client)).isTrue();
    assertThat(rules.get(0).typeMatcher().matches(cluster)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(commands)).isTrue();
    assertThat(rules.get(2).typeMatcher().matches(command)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(command)).isFalse();

    assertThat(count(client, RedisLettuceModule.connectStatefulAsync())).isGreaterThanOrEqualTo(1);
    assertThat(count(cluster, RedisLettuceModule.connectStatefulAsync())).isGreaterThanOrEqualTo(1);
    assertThat(count(commands, RedisLettuceModule.dispatch())).isEqualTo(1);
    int completion = 0;
    for (MethodDescription m : command.getDeclaredMethods()) {
      String name = m.getName();
      if ((name.equals("completeResult") && m.getParameters().isEmpty())
          || (name.equals("completeExceptionally") && m.getParameters().size() == 1)
          || (name.equals("cancel")
              && m.getParameters().size() == 1
              && m.getParameters().get(0).getType().represents(boolean.class))) {
        completion++;
      }
    }
    assertThat(completion)
        .as("completeResult, completeExceptionally, cancel(boolean)")
        .isEqualTo(3);
  }

  private static int count(
      TypeDescription type, net.bytebuddy.matcher.ElementMatcher<MethodDescription> matcher) {
    int n = 0;
    for (MethodDescription m : type.getDeclaredMethods()) {
      if (matcher.matches(m)) {
        n++;
      }
    }
    return n;
  }

  @Test
  @DisplayName(
      "operation text: the command name only (upper case, safe characters, at most 32); a key"
          + " name with control characters replaced, at most 128 characters")
  void operationText() {
    assertThat(LettuceHelper.commandName("get")).isEqualTo("GET");
    assertThat(LettuceHelper.commandName("CLIENT\r\nX")).isEqualTo("CLIENTX");
    assertThat(LettuceHelper.commandName("\u0000\u0001")).isNull();
    assertThat(LettuceHelper.commandName(new String(new char[40]).replace((char) 0, (char) 65)))
        .hasSize(32);
    java.nio.ByteBuffer key =
        java.nio.ByteBuffer.wrap("user:\n42".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(LettuceHelper.keyText(key)).isEqualTo("user:?42");
    assertThat(key.position()).as("the command's buffer is not moved").isZero();
    assertThat(LettuceHelper.keyText(java.nio.ByteBuffer.wrap(new byte[300]))).hasSize(128);
  }
}
