/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redisjedis;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * RedisJedisModule: identity, helpers, witness and the matchers on the real Jedis class files
 * (described with a type pool, nothing loaded): exactly one of the two connection rules matches the
 * Jedis version under test, and its funnel exists.
 */
class RedisJedisModuleTest {
  private final RedisJedisModule module = new RedisJedisModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("redis-jedis");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.REDIS_JEDIS);
    assertThat(module.helperClassNames()).containsExactly(JedisHelper.class.getName());
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(1);
  }

  @Test
  @DisplayName("witness: a loader that sees Jedis, not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "matchers: Jedis 4+ (sendCommand(CommandArguments)) or Jedis 3 (sendCommand(ProtocolCommand,"
          + " byte[][])), never both; readProtocolWithCheckingBroken() exists")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(2);
    TypeDescription connection = pool.describe(RedisJedisModule.CONNECTION).resolve();
    boolean jedis4 = rules.get(0).typeMatcher().matches(connection);
    boolean jedis3 = rules.get(1).typeMatcher().matches(connection);
    assertThat(jedis4).as("exactly one rule").isNotEqualTo(jedis3);
    boolean modern = pool.describe(RedisJedisModule.COMMAND_ARGUMENTS).isResolved();
    assertThat(jedis4).isEqualTo(modern);
    System.out.println("[jedis-under-test] " + (modern ? "Jedis 4+" : "Jedis 3"));
    int funnels = 0;
    int reads = 0;
    for (MethodDescription m : connection.getDeclaredMethods()) {
      if ((modern ? RedisJedisModule.sendArguments() : RedisJedisModule.sendProtocolCommand())
          .matches(m)) {
        funnels++;
      }
      if (RedisJedisModule.read().matches(m)) {
        reads++;
      }
    }
    assertThat(funnels).isEqualTo(1);
    assertThat(reads).isEqualTo(1);
    assertThat(
            connection
                .getDeclaredFields()
                .filter(net.bytebuddy.matcher.ElementMatchers.named("socketFactory")))
        .as("the socketFactory field the send advice reads")
        .hasSize(1);
  }

  @Test
  @DisplayName("operation text: the command name only (ASCII upper case, safe characters, <= 32)")
  void operationText() {
    assertThat(JedisHelper.commandName("get".getBytes(StandardCharsets.US_ASCII))).isEqualTo("GET");
    assertThat(JedisHelper.commandName(new byte[] {0, 1, 2})).isNull();
    assertThat(JedisHelper.keyText("user:\u000142")).isEqualTo("user:?42");
    assertThat(JedisHelper.keyText(new Object())).isNull();
  }
}
