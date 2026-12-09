/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The SNMP side of the server-embedded integrations runner (ADR-0011 C-307 (1), docs/24 section
 * 2.2): network device monitoring polls devices with SNMP v2c and v3 (read only) and receives
 * traps. A sibling of {@code io.argos.server.integrations.spi}: the SQL collection item is bound to
 * a SQL session and a database target, an SNMP item to an {@link
 * io.argos.server.integrations.spi.snmp.SnmpSession} and a {@link
 * io.argos.server.integrations.spi.snmp.DeviceInfo}.
 *
 * <ul>
 *   <li>{@link io.argos.server.integrations.spi.snmp.SnmpItem}: one thing collected from a device
 *       ({@code snmp_reachability}, {@code ping}, {@code snmp_if_state}, {@code snmp_interfaces},
 *       {@code snmp_health}, {@code snmp_inventory}, {@code snmp_topology}).
 *   <li>{@link io.argos.server.integrations.spi.snmp.SnmpSession}: GET, GETNEXT, GETBULK, walk and
 *       table reads. There is no SET (SEC-121): no method of this package can change a device.
 *   <li>{@link io.argos.server.integrations.spi.snmp.SnmpContext}: one run of an item.
 *   <li>{@link io.argos.server.integrations.spi.snmp.NdmSink}: inventory and state events.
 *   <li>{@link io.argos.server.integrations.spi.snmp.DeviceDirectory}, {@link
 *       io.argos.server.integrations.spi.snmp.TrapSecurity} and {@link
 *       io.argos.server.integrations.spi.snmp.SnmpPollTrigger}: what trap reception (NDM-TRAP lane)
 *       gets from the polling side.
 * </ul>
 *
 * <p>No SNMP4J type appears here: {@code org.snmp4j} is used only below {@code
 * io.argos.server.ndm.snmp4j} (ArchUnit, T-SEC-116). Values carry no secret in {@code toString()}
 * (SEC-120): {@link io.argos.server.integrations.spi.snmp.SecretBytes} prints {@code ****} and an
 * octet string prints its length only.
 *
 * <p>Owner: NDM-CORE (ADR-0011 C-307). Other lanes ask for changes in the shared contract notes.
 */
package io.argos.server.integrations.spi.snmp;
