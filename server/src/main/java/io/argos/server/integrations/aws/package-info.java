/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The CloudWatch collection of AWS-hosted monitored databases (docs/21 section 5.4, ADR-0011
 * C-301): the {@code AWS/RDS} metrics of an RDS instance or Aurora cluster through {@code
 * GetMetricData}, the instance facts of {@code DescribeDBInstances} and {@code DescribeDBClusters},
 * and the RDS events (failover, failure, maintenance ...) of {@code DescribeEvents}.
 *
 * <p>A runner of its own ({@link io.argos.server.integrations.aws.CloudWatchRunner}, threads {@code
 * argos-cloudwatch-*}), independent of the JDBC runner: the CloudWatch view of a database keeps
 * coming while the database refuses connections, which is when it matters most. Its health is the
 * collection item {@code cloudwatch} of the target.
 *
 * <p>Portability boundary (as {@code io.argos.server.integrations.runner}): plain Java 21, no
 * Spring, no AWS SDK, no server package other than {@code entity.api} and {@code metricstore.api}.
 * The AWS calls go through {@link io.argos.server.integrations.aws.AwsGateway}; the server's
 * implementation on the AWS SDK for Java v2 is {@code io.argos.server.integrations.embedded.aws},
 * the only package that imports {@code software.amazon.awssdk} (ArchUnit).
 */
package io.argos.server.integrations.aws;
