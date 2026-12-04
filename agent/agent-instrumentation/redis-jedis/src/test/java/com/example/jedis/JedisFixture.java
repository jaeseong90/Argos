/* SPDX-License-Identifier: Apache-2.0 */
package com.example.jedis;

import java.util.List;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;

/**
 * Jedis calls of the redis-jedis module tests, behind signatures with JDK types only (the test
 * classes must not load Jedis before the module is installed). Uses API that Jedis 3.8 and 7.4
 * share. An application package, so the agent's ignore rules do not skip it.
 */
public final class JedisFixture {
  private JedisFixture() {}

  /** A client of {@code host:port} with a socket timeout of {@code timeoutMillis}. */
  public static Object connect(String host, int port, int timeoutMillis) {
    return new Jedis(host, port, timeoutMillis);
  }

  public static String set(Object jedis, String key, String value) {
    return ((Jedis) jedis).set(key, value);
  }

  public static String get(Object jedis, String key) {
    return ((Jedis) jedis).get(key);
  }

  /** {@code SET} and {@code GET} in one pipeline; the replies in order. */
  public static List<Object> pipeline(Object jedis, String key, String value) {
    Pipeline pipeline = ((Jedis) jedis).pipelined();
    pipeline.set(key, value);
    pipeline.get(key);
    return pipeline.syncAndReturnAll();
  }

  public static void close(Object jedis) {
    ((Jedis) jedis).close();
  }
}
