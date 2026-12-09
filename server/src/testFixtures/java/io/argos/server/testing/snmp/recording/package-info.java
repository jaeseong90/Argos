/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Synthetic SNMP recordings of the built-in device profiles (ADR-0011 C-307, docs/24 section 16.1,
 * T-SV-353): {@link io.argos.server.testing.snmp.recording.SyntheticRecordings} generates, from a
 * profile and a seed, the values a device of that profile would answer, with scenarios for counter
 * increase, 32-bit wrap, restart, interface renumbering and link down; {@link
 * io.argos.server.testing.snmp.recording.MapSnmpSession} answers SNMP reads from such a recording
 * in memory. The committed recordings ({@code test/ndm/recordings}) and the snmpsim test image
 * ({@code test/ndm/snmpsim}) use the same generator. Every value is invented; no recorded device
 * data and no third-party recording is used.
 *
 * <p>Owner: NDM-PROFILES.
 */
package io.argos.server.testing.snmp.recording;
