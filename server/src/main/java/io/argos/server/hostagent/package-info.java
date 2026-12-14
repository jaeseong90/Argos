/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The host agent on the server (docs/27 section 3.3, ADR-0011 C-336): host tokens ({@code
 * argos_h_}, SHA-256 only, revocation within 5 s), the host entity of a report ({@code
 * ec2:<instance id>} aliases resolved first), the liveness tracker writing {@code host_agent_up}
 * and {@code nginx_up} every 15 s, and the configuration renderer of {@code
 * deploy/host-agent/config.yaml.tmpl}. The OTLP intake itself is {@code
 * io.argos.server.hostagent.otlp}.
 *
 * <p>Owner: INFRA-HOST lane.
 */
package io.argos.server.hostagent;
