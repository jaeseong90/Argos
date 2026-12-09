/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

/**
 * The cumulative CPU time of the whole JVM process ({@code OperatingSystemMXBean
 * .getProcessCpuTime()} through the handles of {@link OsBean}): the "application CPU" of the cost
 * guard of the JDBC acquisition stacks (10 §20.1, ADR-0011 C-312). The bean is looked up at the
 * first read, on the calling agent thread, never on an application thread or during premain.
 */
public final class ProcessCpu {
  private static volatile OsBean bean;

  private ProcessCpu() {}

  /** CPU nanoseconds of the process so far, or -1 when the JVM does not tell. Never throws. */
  public static long nanos() {
    try {
      OsBean os = bean;
      if (os == null) {
        os = OsBean.jvm();
        bean = os;
      }
      return os.processCpuNanos();
    } catch (Throwable t) {
      return -1L;
    }
  }
}
