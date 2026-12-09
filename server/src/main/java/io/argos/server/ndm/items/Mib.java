/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.snmp.Oid;

/**
 * The fixed numeric OIDs of the built-in items (docs/24 sections 5.1, 6). Names are attribution
 * only (SNMPv2-MIB RFC 3418, IF-MIB RFC 2863, IP-MIB RFC 4293, ENTITY-MIB RFC 6933,
 * SNMP-FRAMEWORK-MIB RFC 3411, LLDP-MIB IEEE 802.1AB, CISCO-CDP-MIB public OIDs).
 */
public final class Mib {

  private Mib() {}

  // SNMPv2-MIB system group
  /** sysDescr.0. */
  public static final Oid SYS_DESCR = Oid.parse("1.3.6.1.2.1.1.1.0");

  /** sysObjectID.0. */
  public static final Oid SYS_OBJECT_ID = Oid.parse("1.3.6.1.2.1.1.2.0");

  /** sysUpTime.0. */
  public static final Oid SYS_UPTIME = Oid.parse("1.3.6.1.2.1.1.3.0");

  /** sysContact.0. */
  public static final Oid SYS_CONTACT = Oid.parse("1.3.6.1.2.1.1.4.0");

  /** sysName.0. */
  public static final Oid SYS_NAME = Oid.parse("1.3.6.1.2.1.1.5.0");

  /** sysLocation.0. */
  public static final Oid SYS_LOCATION = Oid.parse("1.3.6.1.2.1.1.6.0");

  // SNMP-FRAMEWORK-MIB
  /** snmpEngineBoots.0. */
  public static final Oid SNMP_ENGINE_BOOTS = Oid.parse("1.3.6.1.6.3.10.2.1.2.0");

  // IF-MIB
  /** ifNumber.0. */
  public static final Oid IF_NUMBER = Oid.parse("1.3.6.1.2.1.2.1.0");

  /** ifTableLastChange.0. */
  public static final Oid IF_TABLE_LAST_CHANGE = Oid.parse("1.3.6.1.2.1.31.1.5.0");

  /** ifDescr. */
  public static final Oid IF_DESCR = Oid.parse("1.3.6.1.2.1.2.2.1.2");

  /** ifType. */
  public static final Oid IF_TYPE = Oid.parse("1.3.6.1.2.1.2.2.1.3");

  /** ifSpeed. */
  public static final Oid IF_SPEED = Oid.parse("1.3.6.1.2.1.2.2.1.5");

  /** ifPhysAddress. */
  public static final Oid IF_PHYS_ADDRESS = Oid.parse("1.3.6.1.2.1.2.2.1.6");

  /** ifAdminStatus. */
  public static final Oid IF_ADMIN_STATUS = Oid.parse("1.3.6.1.2.1.2.2.1.7");

  /** ifOperStatus. */
  public static final Oid IF_OPER_STATUS = Oid.parse("1.3.6.1.2.1.2.2.1.8");

  /** ifLastChange. */
  public static final Oid IF_LAST_CHANGE = Oid.parse("1.3.6.1.2.1.2.2.1.9");

  /** ifInOctets. */
  public static final Oid IF_IN_OCTETS = Oid.parse("1.3.6.1.2.1.2.2.1.10");

  /** ifInUcastPkts. */
  public static final Oid IF_IN_UCAST = Oid.parse("1.3.6.1.2.1.2.2.1.11");

  /** ifInNUcastPkts. */
  public static final Oid IF_IN_NUCAST = Oid.parse("1.3.6.1.2.1.2.2.1.12");

  /** ifInDiscards. */
  public static final Oid IF_IN_DISCARDS = Oid.parse("1.3.6.1.2.1.2.2.1.13");

  /** ifInErrors. */
  public static final Oid IF_IN_ERRORS = Oid.parse("1.3.6.1.2.1.2.2.1.14");

  /** ifOutOctets. */
  public static final Oid IF_OUT_OCTETS = Oid.parse("1.3.6.1.2.1.2.2.1.16");

  /** ifOutUcastPkts. */
  public static final Oid IF_OUT_UCAST = Oid.parse("1.3.6.1.2.1.2.2.1.17");

  /** ifOutNUcastPkts. */
  public static final Oid IF_OUT_NUCAST = Oid.parse("1.3.6.1.2.1.2.2.1.18");

  /** ifOutDiscards. */
  public static final Oid IF_OUT_DISCARDS = Oid.parse("1.3.6.1.2.1.2.2.1.19");

  /** ifOutErrors. */
  public static final Oid IF_OUT_ERRORS = Oid.parse("1.3.6.1.2.1.2.2.1.20");

  /** ifName. */
  public static final Oid IF_NAME = Oid.parse("1.3.6.1.2.1.31.1.1.1.1");

  /** ifHCInOctets. */
  public static final Oid IF_HC_IN_OCTETS = Oid.parse("1.3.6.1.2.1.31.1.1.1.6");

  /** ifHCInUcastPkts. */
  public static final Oid IF_HC_IN_UCAST = Oid.parse("1.3.6.1.2.1.31.1.1.1.7");

  /** ifHCInMulticastPkts. */
  public static final Oid IF_HC_IN_MULTICAST = Oid.parse("1.3.6.1.2.1.31.1.1.1.8");

  /** ifHCInBroadcastPkts. */
  public static final Oid IF_HC_IN_BROADCAST = Oid.parse("1.3.6.1.2.1.31.1.1.1.9");

  /** ifHCOutOctets. */
  public static final Oid IF_HC_OUT_OCTETS = Oid.parse("1.3.6.1.2.1.31.1.1.1.10");

  /** ifHCOutUcastPkts. */
  public static final Oid IF_HC_OUT_UCAST = Oid.parse("1.3.6.1.2.1.31.1.1.1.11");

  /** ifHCOutMulticastPkts. */
  public static final Oid IF_HC_OUT_MULTICAST = Oid.parse("1.3.6.1.2.1.31.1.1.1.12");

  /** ifHCOutBroadcastPkts. */
  public static final Oid IF_HC_OUT_BROADCAST = Oid.parse("1.3.6.1.2.1.31.1.1.1.13");

  /** ifHighSpeed (Mbit/s). */
  public static final Oid IF_HIGH_SPEED = Oid.parse("1.3.6.1.2.1.31.1.1.1.15");

  /** ifAlias. */
  public static final Oid IF_ALIAS = Oid.parse("1.3.6.1.2.1.31.1.1.1.18");

  /** ifCounterDiscontinuityTime. */
  public static final Oid IF_COUNTER_DISCONTINUITY = Oid.parse("1.3.6.1.2.1.31.1.1.1.19");

  // IP-MIB
  /** ipAdEntIfIndex (IPv4, the index is the address). */
  public static final Oid IP_AD_ENT_IF_INDEX = Oid.parse("1.3.6.1.2.1.4.20.1.2");

  /** ipAddressIfIndex (index: type, length, address bytes). */
  public static final Oid IP_ADDRESS_IF_INDEX = Oid.parse("1.3.6.1.2.1.4.34.1.3");

  // ENTITY-MIB
  /** entPhysicalDescr. */
  public static final Oid ENT_DESCR = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.2");

  /** entPhysicalContainedIn. */
  public static final Oid ENT_CONTAINED_IN = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.4");

  /** entPhysicalClass. */
  public static final Oid ENT_CLASS = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.5");

  /** entPhysicalName. */
  public static final Oid ENT_NAME = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.7");

  /** entPhysicalHardwareRev. */
  public static final Oid ENT_HARDWARE_REV = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.8");

  /** entPhysicalFirmwareRev. */
  public static final Oid ENT_FIRMWARE_REV = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.9");

  /** entPhysicalSoftwareRev. */
  public static final Oid ENT_SOFTWARE_REV = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.10");

  /** entPhysicalSerialNum. */
  public static final Oid ENT_SERIAL = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.11");

  /** entPhysicalModelName. */
  public static final Oid ENT_MODEL = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.13");

  /** entPhysicalIsFRU. */
  public static final Oid ENT_IS_FRU = Oid.parse("1.3.6.1.2.1.47.1.1.1.1.16");

  /** entLastChangeTime.0. */
  public static final Oid ENT_LAST_CHANGE = Oid.parse("1.3.6.1.2.1.47.1.4.1.0");

  // LLDP-MIB (IEEE 802.1AB-2005)
  /** lldpRemChassisId (index: timeMark.localPortNum.remIndex). */
  public static final Oid LLDP_REM_CHASSIS_ID = Oid.parse("1.0.8802.1.1.2.1.4.1.1.5");

  /** lldpRemPortId. */
  public static final Oid LLDP_REM_PORT_ID = Oid.parse("1.0.8802.1.1.2.1.4.1.1.7");

  /** lldpRemPortDesc. */
  public static final Oid LLDP_REM_PORT_DESC = Oid.parse("1.0.8802.1.1.2.1.4.1.1.8");

  /** lldpRemSysName. */
  public static final Oid LLDP_REM_SYS_NAME = Oid.parse("1.0.8802.1.1.2.1.4.1.1.9");

  /**
   * lldpRemManAddrIfSubtype (index: timeMark.localPortNum.remIndex.addrSubtype.addrLen.addr...).
   */
  public static final Oid LLDP_REM_MAN_ADDR_IF_SUBTYPE = Oid.parse("1.0.8802.1.1.2.1.4.2.1.3");

  /** lldpLocPortDesc (index: localPortNum). */
  public static final Oid LLDP_LOC_PORT_DESC = Oid.parse("1.0.8802.1.1.2.1.3.7.1.4");

  // CISCO-CDP-MIB
  /** cdpCacheAddress (index: ifIndex.deviceIndex). */
  public static final Oid CDP_CACHE_ADDRESS = Oid.parse("1.3.6.1.4.1.9.9.23.1.2.1.1.4");

  /** cdpCacheDeviceId. */
  public static final Oid CDP_CACHE_DEVICE_ID = Oid.parse("1.3.6.1.4.1.9.9.23.1.2.1.1.6");

  /** cdpCacheDevicePort. */
  public static final Oid CDP_CACHE_DEVICE_PORT = Oid.parse("1.3.6.1.4.1.9.9.23.1.2.1.1.7");
}
