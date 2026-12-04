/* SPDX-License-Identifier: Apache-2.0 */
package com.example.redis;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Lettuce calls of the redis-lettuce module tests, behind signatures with JDK types only (the test
 * classes must not load Lettuce before the module is installed). An application package, so the
 * agent's ignore rules do not skip it.
 */
public final class LettuceFixture {
  private LettuceFixture() {}

  /** A client and its connection to {@code host:port}, commands time out after {@code timeout}. */
  public static Object[] connect(String host, int port, long timeoutMillis) {
    RedisClient client =
        RedisClient.create(
            RedisURI.Builder.redis(host, port)
                .withTimeout(Duration.ofMillis(timeoutMillis))
                .build());
    StatefulRedisConnection<String, String> connection = client.connect();
    return new Object[] {client, connection};
  }

  /** {@code SET key value} through the synchronous API. */
  public static String set(Object[] handle, String key, String value) {
    return connection(handle).sync().set(key, value);
  }

  /** {@code GET key} through the synchronous API. */
  public static String get(Object[] handle, String key) {
    return connection(handle).sync().get(key);
  }

  /** {@code GET key} through the asynchronous API, waited for here. */
  public static String getAsync(Object[] handle, String key) throws Exception {
    return connection(handle).async().get(key).get(10, TimeUnit.SECONDS);
  }

  /** Closes the connection and shuts the client down without the quiet period. */
  public static void close(Object[] handle) {
    connection(handle).close();
    ((RedisClient) handle[0]).shutdown(0, 2, TimeUnit.SECONDS);
  }

  @SuppressWarnings("unchecked")
  private static StatefulRedisConnection<String, String> connection(Object[] handle) {
    return (StatefulRedisConnection<String, String>) handle[1];
  }
}
