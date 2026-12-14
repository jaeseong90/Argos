/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Small readers of OTLP messages (opentelemetry-proto v1.9.0). They read only the attributes the
 * caller names: the host intake never walks or logs attributes it does not use (SEC-143: process
 * command lines, arguments, owners and pids are never read).
 */
public final class Otlp {

  private Otlp() {}

  /** The value of attribute {@code key} as text (strings, integers, doubles, booleans), or null. */
  public static @Nullable String attribute(List<KeyValue> attributes, String key) {
    for (KeyValue kv : attributes) {
      if (key.equals(kv.getKey())) {
        AnyValue v = kv.getValue();
        return switch (v.getValueCase()) {
          case STRING_VALUE -> v.getStringValue();
          case INT_VALUE -> Long.toString(v.getIntValue());
          case DOUBLE_VALUE -> Double.toString(v.getDoubleValue());
          case BOOL_VALUE -> Boolean.toString(v.getBoolValue());
          default -> null;
        };
      }
    }
    return null;
  }

  /** The number of a data point (double or integer). */
  public static double value(NumberDataPoint p) {
    return switch (p.getValueCase()) {
      case AS_DOUBLE -> p.getAsDouble();
      case AS_INT -> p.getAsInt();
      default -> Double.NaN;
    };
  }

  /** The data points of every metric of a request (all data types). */
  public static long dataPoints(ExportMetricsServiceRequest request) {
    long n = 0;
    for (ResourceMetrics rm : request.getResourceMetricsList()) {
      for (ScopeMetrics sm : rm.getScopeMetricsList()) {
        for (Metric m : sm.getMetricsList()) {
          n += dataPoints(m);
        }
      }
    }
    return n;
  }

  /** The data points of one metric (all data types). */
  public static int dataPoints(Metric m) {
    return switch (m.getDataCase()) {
      case GAUGE -> m.getGauge().getDataPointsCount();
      case SUM -> m.getSum().getDataPointsCount();
      case HISTOGRAM -> m.getHistogram().getDataPointsCount();
      case EXPONENTIAL_HISTOGRAM -> m.getExponentialHistogram().getDataPointsCount();
      case SUMMARY -> m.getSummary().getDataPointsCount();
      default -> 0;
    };
  }

  /** The number data points of a gauge or sum metric, empty for other types. */
  public static List<NumberDataPoint> numbers(Metric m) {
    return switch (m.getDataCase()) {
      case GAUGE -> m.getGauge().getDataPointsList();
      case SUM -> m.getSum().getDataPointsList();
      default -> List.of();
    };
  }

  /** Whether {@code m} is a sum with delta temporality (each point is an increase already). */
  public static boolean isDelta(Metric m) {
    return m.getDataCase() == Metric.DataCase.SUM
        && m.getSum().getAggregationTemporality()
            == io.argos.server.otlp.proto.metrics.v1.AggregationTemporality
                .AGGREGATION_TEMPORALITY_DELTA;
  }
}
