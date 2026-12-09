/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import java.io.Serializable;
import java.util.Collections;
import java.util.Iterator;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snmp4j.log.LogAdapter;
import org.snmp4j.log.LogFactory;
import org.snmp4j.log.LogLevel;

/**
 * SNMP4J's own log statements (docs/24 section 2.4): WARN and above only, through SLF4J, with
 * values scrubbed (SEC-120): SNMP4J prints targets ({@code community=...}), PDUs with their varbind
 * values and hex dumps in some messages. Debug and info are dropped. A throwable is reduced to its
 * class name (its message may carry the same data).
 *
 * <p>SNMP4J binds its loggers when its classes initialise, so {@link #install()} must run before
 * the first SNMP4J class is used (the polling engine calls it first; until then SNMP4J's default is
 * silence).
 */
public final class Snmp4jLogging {

  /** Longest message kept. */
  static final int MAX_MESSAGE = 300;

  private static final Pattern NAMED_SECRET =
      Pattern.compile(
          "(?i)\\b(community|securityName|userName|contextName|password|passphrase|"
              + "authenticationPassphrase|privacyPassphrase|authenticationKey|privacyKey|"
              + "authKey|privKey|key|secret)\\s*[=:]\\s*[^,;\\]\\)\\}\\s]*");
  private static final Pattern VARBIND = Pattern.compile("(\\d+(?:\\.\\d+){3,})\\s*=\\s*[^,;\\]]*");
  private static final Pattern HEX =
      Pattern.compile("(?i)\\b(?:[0-9a-f]{2}[:\\s]){3,}[0-9a-f]{2}\\b");
  private static final Pattern LONG_HEX = Pattern.compile("(?i)\\b[0-9a-f]{16,}\\b");
  private static final Pattern QUOTED = Pattern.compile("'[^']*'|\"[^\"]*\"");
  private static final Pattern VBS = Pattern.compile("(?i)VBS\\[[^\\]]*\\]");

  private static volatile boolean installed;

  private Snmp4jLogging() {}

  /** Installs the factory once (idempotent). */
  public static synchronized void install() {
    if (!installed) {
      LogFactory.setLogFactory(new Factory());
      installed = true;
    }
  }

  /** The message without values, secrets and hex, cut to {@link #MAX_MESSAGE}. */
  static String scrub(@Nullable Object message) {
    if (message == null) {
      return "";
    }
    String s = String.valueOf(message);
    s = VBS.matcher(s).replaceAll("VBS[****]");
    s = NAMED_SECRET.matcher(s).replaceAll("$1=****");
    s = VARBIND.matcher(s).replaceAll("$1 = ****");
    s = QUOTED.matcher(s).replaceAll("'****'");
    s = HEX.matcher(s).replaceAll("****");
    s = LONG_HEX.matcher(s).replaceAll("****");
    StringBuilder out = new StringBuilder(Math.min(s.length(), MAX_MESSAGE));
    for (int i = 0; i < s.length() && out.length() < MAX_MESSAGE; i++) {
      char c = s.charAt(i);
      out.append(Character.isISOControl(c) ? ' ' : c);
    }
    return out.toString();
  }

  private static final class Factory extends LogFactory {
    @Override
    protected LogAdapter createLogger(Class<?> c) {
      return new Adapter(LoggerFactory.getLogger(c.getName()));
    }

    @Override
    protected LogAdapter createLogger(String className) {
      return new Adapter(LoggerFactory.getLogger(className));
    }
  }

  private static final class Adapter implements LogAdapter {
    private final Logger log;

    Adapter(Logger log) {
      this.log = log;
    }

    @Override
    public boolean isDebugEnabled() {
      return false;
    }

    @Override
    public boolean isInfoEnabled() {
      return false;
    }

    @Override
    public boolean isWarnEnabled() {
      return log.isWarnEnabled();
    }

    @Override
    public void debug(Serializable message) {}

    @Override
    public void info(CharSequence message) {}

    @Override
    public void warn(Serializable message) {
      if (log.isWarnEnabled()) {
        log.warn("snmp4j: {}", scrub(message));
      }
    }

    @Override
    public void error(Serializable message) {
      log.error("snmp4j: {}", scrub(message));
    }

    @Override
    public void error(CharSequence message, Throwable throwable) {
      log.error(
          "snmp4j: {} ({})",
          scrub(message),
          throwable == null ? "-" : throwable.getClass().getName());
    }

    @Override
    public void fatal(Object message) {
      log.error("snmp4j: {}", scrub(message));
    }

    @Override
    public void fatal(CharSequence message, Throwable throwable) {
      error(message, throwable);
    }

    @Override
    public void setLogLevel(LogLevel level) {}

    @Override
    public LogLevel getLogLevel() {
      return LogLevel.WARN;
    }

    @Override
    public LogLevel getEffectiveLogLevel() {
      return LogLevel.WARN;
    }

    @Override
    public String getName() {
      return log.getName();
    }

    @Override
    public Iterator<?> getLogHandler() {
      return Collections.emptyIterator();
    }
  }
}
