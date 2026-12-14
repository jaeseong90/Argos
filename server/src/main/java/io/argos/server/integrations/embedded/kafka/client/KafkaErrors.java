/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka.client;

import io.argos.server.integrations.kafka.KafkaFailure;
import io.argos.server.integrations.kafka.KafkaReasons;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.SslAuthenticationException;
import org.apache.kafka.common.errors.UnsupportedVersionException;

/**
 * Maps the errors of the Kafka client to the reasons of {@link KafkaReasons}. The detail is the
 * error class (and its root cause class), never the message: a Kafka message may quote the
 * configuration.
 */
final class KafkaErrors {
  private KafkaErrors() {}

  /** The step a failure happened in (a timeout of the first call means the brokers are gone). */
  enum Call {
    CONNECT,
    OTHER
  }

  /** The failure of {@code error} in {@code call}; {@code awsIam} names the sign-in. */
  static KafkaFailure failure(Throwable error, Call call, boolean awsIam) {
    Throwable e = unwrap(error);
    if (e instanceof InterruptedException) {
      Thread.currentThread().interrupt();
      return new KafkaFailure(KafkaReasons.ERROR, "interrupted");
    }
    String detail = detail(e);
    if (e instanceof SslAuthenticationException) {
      return new KafkaFailure(KafkaReasons.TLS_FAILED, detail);
    }
    if (e instanceof AuthenticationException) {
      return new KafkaFailure(
          awsIam ? KafkaReasons.AWS_CREDENTIALS : KafkaReasons.AUTH_FAILED, detail);
    }
    if (e instanceof AuthorizationException) {
      return new KafkaFailure(KafkaReasons.NOT_AUTHORIZED, detail);
    }
    if (e instanceof org.apache.kafka.common.errors.TimeoutException
        || e instanceof TimeoutException) {
      return new KafkaFailure(
          call == Call.CONNECT ? KafkaReasons.UNREACHABLE : KafkaReasons.TIMEOUT, detail);
    }
    if (has(e, UnknownHostException.class)) {
      return new KafkaFailure(KafkaReasons.UNREACHABLE, detail);
    }
    if (e instanceof ConfigException || has(e, ConfigException.class)) {
      // "No resolvable bootstrap urls" is a configuration error of the client: DNS in practice.
      String m = String.valueOf(rootOf(e).getMessage()).toLowerCase(Locale.ROOT);
      return new KafkaFailure(
          m.contains("resolvable") ? KafkaReasons.UNREACHABLE : KafkaReasons.CONFIGURATION, detail);
    }
    if (e instanceof UnsupportedVersionException) {
      return new KafkaFailure(KafkaReasons.ERROR, detail + " (broker version)");
    }
    return new KafkaFailure(KafkaReasons.ERROR, detail);
  }

  /** Whether {@code error} (unwrapped) is an authorization error. */
  static boolean authorization(Throwable error) {
    return unwrap(error) instanceof AuthorizationException;
  }

  private static Throwable unwrap(Throwable e) {
    Throwable t = e;
    while ((t instanceof ExecutionException || t instanceof CompletionException)
        && t.getCause() != null) {
      t = t.getCause();
    }
    return t;
  }

  /** Causes followed at most (a cause chain may loop). */
  private static final int MAX_DEPTH = 16;

  private static boolean has(Throwable e, Class<? extends Throwable> type) {
    Throwable t = e;
    for (int i = 0; t != null && i < MAX_DEPTH; i++) {
      if (type.isInstance(t)) {
        return true;
      }
      t = t.getCause();
    }
    return false;
  }

  private static Throwable rootOf(Throwable e) {
    Throwable t = e;
    for (int i = 0; i < MAX_DEPTH && t.getCause() != null; i++) {
      t = t.getCause();
    }
    return t;
  }

  private static String detail(Throwable e) {
    String top = e.getClass().getSimpleName();
    String root = rootOf(e).getClass().getSimpleName();
    return e.getCause() == null ? top : top + " (" + root + ")";
  }
}
