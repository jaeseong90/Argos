/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session.api;

import io.argos.proto.v1.CrashReport;

/**
 * Receives the {@code CrashReport} messages of the session stream (ADR-0010 C-282 (2)): the JVM
 * crash logs of earlier processes of an instance. The session handler calls it on the stream's
 * thread with the instance of the session the message arrived on, after the protocol caps; an
 * implementation hands the report off and returns quickly, and never throws (the handler catches
 * and counts).
 */
public interface CrashReportSink {

  /**
   * One report.
   *
   * @param appId the application of the session the message arrived on
   * @param env its environment
   * @param instanceId its instance
   * @param report the message as received (body: collected data, the agent's allowed sections)
   */
  void onReport(int appId, String env, int instanceId, CrashReport report);
}
