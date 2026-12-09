/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/** An in-memory {@link SnmpSession} over a sorted OID map (unit tests of the engine). */
public final class MapSession implements SnmpSession {

  private final NavigableMap<Oid, SnmpValue> data = new TreeMap<>();
  private int requests;
  private int varBinds;

  /** A session with these values. */
  public MapSession(Map<Oid, SnmpValue> values) {
    data.putAll(values);
  }

  /** Sets one value. */
  public MapSession put(String oid, SnmpValue value) {
    data.put(Oid.parse(oid), value);
    return this;
  }

  /** Removes every value (a device replaced by another). */
  public MapSession clear() {
    data.clear();
    return this;
  }

  @Override
  public SnmpVersion version() {
    return SnmpVersion.V2C;
  }

  @Override
  public List<VarBind> get(List<Oid> oids) {
    requests++;
    List<VarBind> out = new ArrayList<>();
    for (Oid o : oids) {
      SnmpValue v = data.get(o);
      out.add(new VarBind(o, v == null ? SnmpValue.noSuchObject() : v));
    }
    varBinds += out.size();
    return out;
  }

  @Override
  public List<VarBind> getNext(List<Oid> oids) {
    requests++;
    List<VarBind> out = new ArrayList<>();
    for (Oid o : oids) {
      Map.Entry<Oid, SnmpValue> e = data.higherEntry(o);
      out.add(
          e == null
              ? new VarBind(o, SnmpValue.endOfMibView())
              : new VarBind(e.getKey(), e.getValue()));
    }
    varBinds += out.size();
    return out;
  }

  @Override
  public List<VarBind> walk(Oid root, int limit) {
    requests++;
    List<VarBind> out = new ArrayList<>();
    for (Map.Entry<Oid, SnmpValue> e : data.tailMap(root, false).entrySet()) {
      if (!e.getKey().startsWith(root) || out.size() >= limit) {
        break;
      }
      out.add(new VarBind(e.getKey(), e.getValue()));
    }
    varBinds += out.size();
    return out;
  }

  @Override
  public SnmpTable bulkTable(List<Oid> columns, int limit) {
    List<VarBind> all = new ArrayList<>();
    boolean truncated = false;
    for (Oid c : columns) {
      List<VarBind> w = walk(c, limit - all.size());
      all.addAll(w);
      if (all.size() >= limit) {
        truncated = true;
        break;
      }
    }
    return SnmpTable.fromVarBinds(columns, all, truncated);
  }

  @Override
  public SnmpTable getRows(List<Oid> columns, List<Oid> indexes) {
    List<VarBind> all = new ArrayList<>();
    for (Oid i : indexes) {
      for (Oid c : columns) {
        SnmpValue v = data.get(c.append(i));
        if (v != null) {
          all.add(new VarBind(c.append(i), v));
        }
      }
    }
    requests++;
    return SnmpTable.fromVarBinds(columns, all, false);
  }

  @Override
  public int requests() {
    return requests;
  }

  @Override
  public int varBinds() {
    return varBinds;
  }

  @Override
  public int getBatch() {
    return DEFAULT_GET_BATCH;
  }

  @Override
  public int maxRepetitions() {
    return DEFAULT_MAX_REPETITIONS;
  }
}
