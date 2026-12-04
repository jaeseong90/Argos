/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * What the listeners received, per channel ({@code kafka:<topic>}, {@code kafka-batch:<topic>},
 * {@code jms:<queue>}): message and invocation counts and the last {@code traceparent} seen, for
 * {@code GET /api/received}. Bounded by the fixed set of listeners.
 */
@Component
public class Received {
  private final Map<String, AtomicLong> messages = new ConcurrentHashMap<>();
  private final Map<String, AtomicLong> invocations = new ConcurrentHashMap<>();
  private final Map<String, String> traceparents = new ConcurrentHashMap<>();

  /** {@code count} messages arrived on {@code channel} in one listener invocation. */
  public void record(String channel, int count, String traceparent) {
    messages.computeIfAbsent(channel, c -> new AtomicLong()).addAndGet(count);
    invocations.computeIfAbsent(channel, c -> new AtomicLong()).incrementAndGet();
    if (traceparent != null) {
      traceparents.put(channel, traceparent);
    }
  }

  /** {@code {channel: {messages, invocations, lastTraceparent}}}. */
  public Map<String, Object> describe() {
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<String, AtomicLong> e : messages.entrySet()) {
      Map<String, Object> channel = new LinkedHashMap<>();
      channel.put("messages", e.getValue().get());
      AtomicLong calls = invocations.get(e.getKey());
      channel.put("invocations", calls == null ? 0 : calls.get());
      channel.put("lastTraceparent", traceparents.get(e.getKey()));
      out.put(e.getKey(), channel);
    }
    return out;
  }
}
