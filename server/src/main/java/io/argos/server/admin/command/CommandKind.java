/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.command;

import io.argos.proto.v1.CommandType;
import io.argos.server.auth.Role;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The closed list of remote commands (11 §8.2 {@code CommandType}, 16 §1.4, §5.1; 14 §4.10 API
 * names): nothing outside this enum can be requested or sent (SEC-91). The role is the minimum to
 * request the command (operator: thread dump, thread stack, self diagnosis, loaded classes;
 * administrator: config reload, environment dump, heap histogram, GC run, SEC-21, ADR-0010 C-279
 * (5); heap dump, SEC-94, C-282 (3); operator: active profile, ADR-0011 C-319).
 */
public enum CommandKind {
  /** Full thread dump. */
  THREAD_DUMP("thread_dump", CommandType.THREAD_DUMP, Role.OPERATOR, "thread_dump"),
  /** One thread's stack ({@code thread_id} or {@code tx_id}). */
  THREAD_STACK("thread_stack", CommandType.THREAD_STACK, Role.OPERATOR, "thread_dump"),
  /** The agent's self diagnosis report. */
  SELF_DIAGNOSIS("self_diagnosis", CommandType.SELF_DIAGNOSTICS, Role.OPERATOR, null),
  /** Reload of the agent's local configuration file. */
  RELOAD_CONFIG("reload_config", CommandType.CONFIG_RELOAD, Role.ADMIN, null),
  /** Environment variables and system properties, masked by the agent (SEC-20). */
  ENV_DUMP("env_dump", CommandType.ENV_DUMP, Role.ADMIN, "env_dump"),
  /** The 100 classes with the most heap bytes (HotSpot GC.class_histogram: a full GC first). */
  HEAP_HISTOGRAM("heap_histogram", CommandType.HEAP_HISTOGRAM, Role.ADMIN, null),
  /** One explicit garbage collection. */
  GC_RUN("gc_run", CommandType.GC_RUN, Role.ADMIN, null),
  /** The loaded class count and names under a package prefix ({@code prefix}), at most 5,000. */
  LOADED_CLASSES("loaded_classes", CommandType.LOADED_CLASSES, Role.OPERATOR, null),
  /**
   * A heap dump (ADR-0010 C-282 (3)): the result is the agent's acknowledgement only; the dump
   * travels over {@code UploadArtifact} into {@code heap_dumps}.
   */
  HEAP_DUMP("heap_dump", CommandType.HEAP_DUMP, Role.ADMIN, null),
  /**
   * The steps a running transaction ({@code tx_id}) has recorded so far, an approximate copy
   * (ADR-0011 C-319, 12 §5.14.4). Viewing it is {@code SENSITIVE_VIEW} only when it shows {@code
   * full} bind values (decided when the result is read).
   */
  ACTIVE_PROFILE("active_profile", CommandType.ACTIVE_PROFILE, Role.OPERATOR, null);

  /**
   * The server-side cooldown of the commands that stop or load the JVM (ADR-0010 C-279 (5): heap
   * histogram and GC run, 10 minutes per instance; the agent enforces the same).
   */
  public static final Duration HEAVY_COOLDOWN = Duration.ofMinutes(10);

  /**
   * The server-side cooldown of the heap dump (ADR-0010 C-282 (3): 30 minutes per instance; the
   * agent enforces the same).
   */
  public static final Duration HEAP_DUMP_COOLDOWN = Duration.ofMinutes(30);

  /** The server-side cooldown of the active profile (ADR-0011 C-319: 1 second per instance). */
  public static final Duration ACTIVE_PROFILE_COOLDOWN = Duration.ofSeconds(1);

  private final String wire;
  private final CommandType proto;
  private final Role role;
  private final @Nullable String sensitiveView;

  CommandKind(String wire, CommandType proto, Role role, @Nullable String sensitiveView) {
    this.wire = wire;
    this.proto = proto;
    this.role = role;
    this.sensitiveView = sensitiveView;
  }

  /** The API and storage name ({@code commands.type}). */
  public String wire() {
    return wire;
  }

  /** The protocol value. */
  public CommandType proto() {
    return proto;
  }

  /** The minimum role that may request it. */
  public Role role() {
    return role;
  }

  /**
   * The {@code SENSITIVE_VIEW} type of a result view (16 §5.7: {@code env_dump}, {@code
   * thread_dump}), null when viewing its result is not a sensitive view.
   */
  public @Nullable String sensitiveView() {
    return sensitiveView;
  }

  /**
   * The cooldown the server checks per instance before sending ({@link #HEAVY_COOLDOWN} for the
   * heap histogram and the GC run, {@link #HEAP_DUMP_COOLDOWN} for the heap dump), {@link
   * Duration#ZERO} for the others (the agent's own cooldowns apply, 16 §5.2).
   */
  public Duration cooldown() {
    if (this == HEAP_DUMP) {
      return HEAP_DUMP_COOLDOWN;
    }
    if (this == ACTIVE_PROFILE) {
      return ACTIVE_PROFILE_COOLDOWN;
    }
    return this == HEAP_HISTOGRAM || this == GC_RUN ? HEAVY_COOLDOWN : Duration.ZERO;
  }

  /** Whether the result shows threads ({@code threads[]}, {@code deadlocks[]}). */
  public boolean threads() {
    return this == THREAD_DUMP || this == THREAD_STACK;
  }

  /** The kind of an API name. */
  public static Optional<CommandKind> of(@Nullable String wire) {
    if (wire == null) {
      return Optional.empty();
    }
    for (CommandKind k : values()) {
      if (k.wire.equals(wire)) {
        return Optional.of(k);
      }
    }
    return Optional.empty();
  }
}
