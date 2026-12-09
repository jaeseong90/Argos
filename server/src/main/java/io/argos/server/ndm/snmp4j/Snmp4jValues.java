/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.util.Objects;
import org.snmp4j.smi.Counter32;
import org.snmp4j.smi.Counter64;
import org.snmp4j.smi.Gauge32;
import org.snmp4j.smi.Integer32;
import org.snmp4j.smi.IpAddress;
import org.snmp4j.smi.Null;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.Opaque;
import org.snmp4j.smi.SMIConstants;
import org.snmp4j.smi.TimeTicks;
import org.snmp4j.smi.UnsignedInteger32;
import org.snmp4j.smi.Variable;
import org.snmp4j.smi.VariableBinding;

/**
 * Conversions between SNMP4J values and the SPI value types (no SNMP4J type leaves this package).
 */
final class Snmp4jValues {

  private Snmp4jValues() {}

  static OID toOid(Oid oid) {
    return new OID(oid.toIntArray());
  }

  static Oid fromOid(OID oid) {
    return Oid.of(oid.getValue());
  }

  /**
   * The SPI value of an SNMP4J variable, chosen by its BER syntax (not by class: Gauge32, Counter32
   * and TimeTicks share a superclass, Opaque extends OctetString).
   */
  static SnmpValue toValue(Variable v) {
    return switch (v.getSyntax()) {
      case SMIConstants.SYNTAX_INTEGER -> SnmpValue.integer(((Integer32) v).getValue());
      case SMIConstants.SYNTAX_OCTET_STRING -> SnmpValue.octets(((OctetString) v).getValue());
      case SMIConstants.SYNTAX_OBJECT_IDENTIFIER -> SnmpValue.oid(fromOid((OID) v));
      case SMIConstants.SYNTAX_IPADDRESS -> {
        byte[] address = ((IpAddress) v).getInetAddress().getAddress();
        yield address.length == 4 ? SnmpValue.ipAddress(address) : SnmpValue.octets(address);
      }
      case SMIConstants.SYNTAX_COUNTER32 -> SnmpValue.counter32(((UnsignedInteger32) v).getValue());
      case SMIConstants.SYNTAX_GAUGE32 -> SnmpValue.gauge32(((UnsignedInteger32) v).getValue());
      case SMIConstants.SYNTAX_TIMETICKS -> SnmpValue.timeTicks(((UnsignedInteger32) v).getValue());
      case SMIConstants.SYNTAX_OPAQUE -> SnmpValue.opaque(((OctetString) v).getValue());
      case SMIConstants.SYNTAX_COUNTER64 -> SnmpValue.counter64(((Counter64) v).getValue());
      case SMIConstants.EXCEPTION_NO_SUCH_OBJECT -> SnmpValue.noSuchObject();
      case SMIConstants.EXCEPTION_NO_SUCH_INSTANCE -> SnmpValue.noSuchInstance();
      case SMIConstants.EXCEPTION_END_OF_MIB_VIEW -> SnmpValue.endOfMibView();
      default -> SnmpValue.nul();
    };
  }

  /** The SNMP4J variable of an SPI value. */
  static Variable toVariable(SnmpValue v) {
    return switch (v.type()) {
      case INTEGER -> new Integer32((int) v.longValue());
      case OCTET_STRING -> new OctetString(v.bytes());
      case OBJECT_IDENTIFIER -> toOid(Objects.requireNonNull(v.oidValue()));
      case IP_ADDRESS -> new IpAddress(v.bytes());
      case COUNTER32 -> new Counter32(v.longValue());
      case GAUGE32 -> new Gauge32(v.longValue());
      case TIMETICKS -> new TimeTicks(v.longValue());
      case OPAQUE -> new Opaque(v.bytes());
      case COUNTER64 -> new Counter64(v.longValue());
      case NULL -> new Null();
      case NO_SUCH_OBJECT -> Null.noSuchObject;
      case NO_SUCH_INSTANCE -> Null.noSuchInstance;
      case END_OF_MIB_VIEW -> Null.endOfMibView;
    };
  }

  static VarBind toVarBind(VariableBinding vb) {
    return new VarBind(fromOid(vb.getOid()), toValue(vb.getVariable()));
  }
}
