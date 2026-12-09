/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp.recording;

import java.util.Map;

/**
 * The invented identity of each synthetic device: sysObjectID (under the vendor's enterprise arc so
 * that the profile matches), sysDescr (in the shape the profile's {@code extract} and {@code
 * sys_descr_contains} expect), host name and interface naming. Every string is made up for the
 * tests; none is copied from a device or a third-party recording.
 */
public final class DeviceTemplates {

  private DeviceTemplates() {}

  /**
   * A synthetic device.
   *
   * @param sysObjectId the sysObjectID
   * @param sysDescr the sysDescr
   * @param sysName the sysName
   * @param ifName the interface name pattern: {@code {n}} is the 1-based and {@code {n0}} the
   *     0-based port number
   * @param ports physical interfaces (a software loopback is added)
   * @param speedMbps the speed of the physical interfaces
   * @param chassisModel the chassis model (ENTITY-MIB)
   * @param vendorName the manufacturer name of the inventory rows
   */
  public record Template(
      String sysObjectId,
      String sysDescr,
      String sysName,
      String ifName,
      int ports,
      long speedMbps,
      String chassisModel,
      String vendorName) {}

  /** Devices of the abstract profiles: the IANA documentation enterprise number 32473. */
  private static Template abstractDevice(String profile, int n) {
    return new Template(
        "1.3.6.1.4.1.32473.1." + n,
        "Argos synthetic test device for the " + profile + " profile",
        "synth-" + profile + ".example.net",
        "eth{n0}",
        4,
        1_000,
        "SYNTH-" + n,
        "Example");
  }

  private static final Map<String, Template> TEMPLATES =
      Map.ofEntries(
          Map.entry("base", abstractDevice("base", 1)),
          Map.entry("if-mib", abstractDevice("if-mib", 2)),
          Map.entry("ip-mib", abstractDevice("ip-mib", 3)),
          Map.entry("host-resources", abstractDevice("host-resources", 4)),
          Map.entry("entity", abstractDevice("entity", 5)),
          Map.entry("entity-sensor", abstractDevice("entity-sensor", 6)),
          Map.entry("bgp4", abstractDevice("bgp4", 7)),
          Map.entry("lldp", abstractDevice("lldp", 8)),
          Map.entry("cdp", abstractDevice("cdp", 9)),
          Map.entry("generic", abstractDevice("generic", 10)),
          Map.entry(
              "ucd",
              new Template(
                  "1.3.6.1.4.1.8072.3.2.10",
                  "Linux synth-srv-01 6.1.0-21-amd64 #1 SMP PREEMPT_DYNAMIC Debian 6.1.90-1 x86_64",
                  "synth-srv-01.example.net",
                  "ens{n0}",
                  2,
                  10_000,
                  "SYNTH-SERVER-1U",
                  "Example")),
          Map.entry(
              "ups-mib",
              new Template(
                  "1.3.6.1.2.1.33",
                  "Synthetic UPS network card, RFC 1628 agent 2.4.1",
                  "synth-ups-01.example.net",
                  "eth{n0}",
                  1,
                  100,
                  "SYNTH-UPS-3000",
                  "Example")),
          Map.entry(
              "printer",
              new Template(
                  "1.3.6.1.4.1.1347.41.900",
                  "SYNTHETIC P-1000 Printer",
                  "synth-prn-01.example.net",
                  "eth{n0}",
                  1,
                  1_000,
                  "SYNTH-P-1000",
                  "Example")),
          Map.entry(
              "cisco-ios",
              new Template(
                  "1.3.6.1.4.1.9.1.9001",
                  "Cisco IOS XE Software, Version 17.09.04a, Catalyst L3 Switch Software"
                      + " (synthetic)",
                  "synth-cat-01.example.net",
                  "GigabitEthernet1/0/{n}",
                  6,
                  1_000,
                  "SYNTH-C9300-24T",
                  "Cisco Systems")),
          Map.entry(
              "cisco-nxos",
              new Template(
                  "1.3.6.1.4.1.9.12.3.1.3.9002",
                  "Cisco NX-OS(tm) n9000, Software (n9000-dk9), Version 10.3(4a), RELEASE"
                      + " SOFTWARE (synthetic)",
                  "synth-nx-01.example.net",
                  "Ethernet1/{n}",
                  6,
                  10_000,
                  "SYNTH-N9K-C93180",
                  "Cisco Systems")),
          Map.entry(
              "cisco-asa",
              new Template(
                  "1.3.6.1.4.1.9.1.9003",
                  "Cisco Adaptive Security Appliance Version 9.18(4)",
                  "synth-asa-01.example.net",
                  "GigabitEthernet0/{n0}",
                  4,
                  1_000,
                  "SYNTH-ASA-5516",
                  "Cisco Systems")),
          Map.entry(
              "juniper-junos",
              new Template(
                  "1.3.6.1.4.1.2636.1.1.1.2.9004",
                  "Juniper Networks, Inc. mx204 internet router, kernel JUNOS 22.4R3.25, Build"
                      + " date: 2024-01-01 00:00:00 UTC (synthetic)",
                  "synth-mx-01.example.net",
                  "ge-0/0/{n0}",
                  6,
                  10_000,
                  "SYNTH-MX204",
                  "Juniper Networks")),
          Map.entry(
              "arista-eos",
              new Template(
                  "1.3.6.1.4.1.30065.1.3011.9005",
                  "Arista Networks EOS version 4.31.2F running on an Arista Networks"
                      + " DCS-7050SX3-48YC8",
                  "synth-leaf-01.example.net",
                  "Ethernet{n}",
                  6,
                  25_000,
                  "SYNTH-DCS-7050SX3",
                  "Arista Networks")),
          Map.entry(
              "hpe-aruba-os-switch",
              new Template(
                  "1.3.6.1.4.1.11.2.3.7.11.9006",
                  "Aruba JL253A 2930F-24G-4SFP+ Switch, revision WC.16.11.0016, ROM WC.16.01.0010"
                      + " (synthetic)",
                  "synth-access-01.example.net",
                  "{n}",
                  6,
                  1_000,
                  "SYNTH-JL253A",
                  "Hewlett Packard Enterprise")),
          Map.entry(
              "hpe-aos-cx",
              new Template(
                  "1.3.6.1.4.1.47196.4.1.1.1.9007",
                  "Aruba JL659A 6300M 48SR5 CL6 PoE 4SFP56 Swch FL.10.13.1010",
                  "synth-cx-01.example.net",
                  "1/1/{n}",
                  6,
                  10_000,
                  "SYNTH-JL659A",
                  "Hewlett Packard Enterprise")),
          Map.entry(
              "aruba-controller",
              new Template(
                  "1.3.6.1.4.1.14823.1.1.9008",
                  "ArubaOS (MODEL: Aruba7210), Version 8.11.2.1 (89123)",
                  "synth-mc-01.example.net",
                  "GE0/0/{n0}",
                  4,
                  10_000,
                  "SYNTH-7210",
                  "Aruba")),
          Map.entry(
              "hpe-comware",
              new Template(
                  "1.3.6.1.4.1.25506.11.1.9009",
                  "HPE Comware Platform Software, Software Version 7.1.070, Release 3612P07"
                      + " (synthetic)",
                  "synth-cw-01.example.net",
                  "GigabitEthernet1/0/{n}",
                  6,
                  1_000,
                  "SYNTH-5130-24G",
                  "Hewlett Packard Enterprise")),
          Map.entry(
              "fortinet-fortigate",
              new Template(
                  "1.3.6.1.4.1.12356.101.1.9010",
                  "FortiGate-100F",
                  "synth-fgt-01.example.net",
                  "port{n}",
                  6,
                  1_000,
                  "SYNTH-FG-100F",
                  "Fortinet")),
          Map.entry(
              "paloalto-panos",
              new Template(
                  "1.3.6.1.4.1.25461.2.3.9011",
                  "Palo Alto Networks PA-3200 series firewall",
                  "synth-pa-01.example.net",
                  "ethernet1/{n}",
                  6,
                  10_000,
                  "SYNTH-PA-3220",
                  "Palo Alto Networks")),
          Map.entry(
              "checkpoint-gaia",
              new Template(
                  "1.3.6.1.4.1.2620.1.6.123.1.9012",
                  "Linux synth-gw-01 3.10.0-1160.15.2cpx86_64 #1 SMP x86_64",
                  "synth-gw-01.example.net",
                  "eth{n}",
                  4,
                  1_000,
                  "SYNTH-6200",
                  "Check Point")),
          Map.entry(
              "f5-bigip",
              new Template(
                  "1.3.6.1.4.1.3375.2.1.3.4.9013",
                  "BIG-IP i5800 : Linux 3.10.0 : BIG-IP software release 16.1.4.1 (synthetic)",
                  "synth-ltm-01.example.net",
                  "1.{n}",
                  4,
                  10_000,
                  "SYNTH-I5800",
                  "F5")),
          Map.entry(
              "dell-idrac",
              new Template(
                  "1.3.6.1.4.1.674.10892.5",
                  "Synthetic iDRAC controller",
                  "synth-idrac-01.example.net",
                  "NIC.Embedded.{n}",
                  1,
                  1_000,
                  "SYNTH-R750",
                  "Dell")),
          Map.entry(
              "dell-os10",
              new Template(
                  "1.3.6.1.4.1.674.11000.5000.100.2.9014",
                  "Dell EMC Networking OS10 Enterprise.\r\nSystem Description: S5248F-ON"
                      + " 10.5.5.1\r\nOS Version: 10.5.5.1\r\nSystem Type: S5248F-ON\r\n",
                  "synth-os10-01.example.net",
                  "ethernet1/1/{n}",
                  6,
                  25_000,
                  "SYNTH-S5248F",
                  "Dell")),
          Map.entry(
              "synology-dsm",
              new Template(
                  "1.3.6.1.4.1.8072.3.2.10",
                  "Linux synth-nas-01 4.4.302+ #72806 SMP x86_64 GNU/Linux synology_geminilake_920+",
                  "synth-nas-01.example.net",
                  "eth{n0}",
                  2,
                  1_000,
                  "SYNTH-DS920",
                  "Synology")),
          Map.entry(
              "apc-ups",
              new Template(
                  "1.3.6.1.4.1.318.1.3.9015",
                  "APC Web/SNMP Management Card (synthetic)",
                  "synth-apc-01.example.net",
                  "eth{n0}",
                  1,
                  100,
                  "SYNTH-SMT1500",
                  "APC")),
          Map.entry(
              "dasan",
              new Template(
                  "1.3.6.1.4.1.6296.1.2.1.9016",
                  "DASAN V5824G (synthetic)",
                  "synth-ds-01.example.net",
                  "ge{n}",
                  6,
                  1_000,
                  "SYNTH-V5824G",
                  "DASAN")));

  /** The template of a profile; an abstract device for a profile without its own. */
  public static Template of(String profile) {
    Template t = TEMPLATES.get(profile);
    return t != null ? t : abstractDevice(profile, 99);
  }
}
