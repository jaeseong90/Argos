/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp.recording;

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
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * An in-memory {@link SnmpSession} over a recording (no network): GET answers noSuchInstance for a
 * missing OID, GETNEXT and walks follow the OID order, a table read walks each column. It counts
 * requests and varbinds like a real session, so profile tests can see what a poll would read.
 */
public final class MapSnmpSession implements SnmpSession {

  private final NavigableMap<Oid, SnmpValue> values;
  private int requests;
  private int varBinds;

  /** A session over {@code values} (copied). */
  public MapSnmpSession(SortedMap<Oid, SnmpValue> values) {
    this.values = new TreeMap<>(values);
  }

  @Override
  public SnmpVersion version() {
    return SnmpVersion.V2C;
  }

  @Override
  public List<VarBind> get(List<Oid> oids) {
    requests += Math.max(1, (oids.size() + DEFAULT_GET_BATCH - 1) / DEFAULT_GET_BATCH);
    List<VarBind> out = new ArrayList<>(oids.size());
    for (Oid oid : oids) {
      SnmpValue v = values.get(oid);
      out.add(new VarBind(oid, v != null ? v : SnmpValue.noSuchInstance()));
    }
    varBinds += out.size();
    return out;
  }

  @Override
  public List<VarBind> getNext(List<Oid> oids) {
    requests++;
    List<VarBind> out = new ArrayList<>(oids.size());
    for (Oid oid : oids) {
      Map.Entry<Oid, SnmpValue> next = values.higherEntry(oid);
      out.add(
          next != null
              ? new VarBind(next.getKey(), next.getValue())
              : new VarBind(oid, SnmpValue.endOfMibView()));
    }
    varBinds += out.size();
    return out;
  }

  @Override
  public List<VarBind> walk(Oid root, int limit) {
    List<VarBind> out = new ArrayList<>();
    for (Map.Entry<Oid, SnmpValue> e : values.tailMap(root, false).entrySet()) {
      if (!e.getKey().startsWith(root) || out.size() >= limit) {
        break;
      }
      out.add(new VarBind(e.getKey(), e.getValue()));
    }
    requests += 1 + out.size() / DEFAULT_MAX_REPETITIONS;
    varBinds += out.size();
    return out;
  }

  @Override
  public SnmpTable bulkTable(List<Oid> columns, int limit) {
    List<VarBind> all = new ArrayList<>();
    boolean truncated = false;
    for (Oid column : columns) {
      int left = limit - all.size();
      if (left <= 0) {
        truncated = true;
        break;
      }
      List<VarBind> part = walk(column, left);
      all.addAll(part);
      if (part.size() >= left) {
        truncated = true;
      }
    }
    return SnmpTable.fromVarBinds(columns, all, truncated);
  }

  @Override
  public SnmpTable getRows(List<Oid> columns, List<Oid> indexes) {
    List<Oid> oids = new ArrayList<>();
    for (Oid index : indexes) {
      for (Oid column : columns) {
        oids.add(column.append(index));
      }
    }
    return SnmpTable.fromVarBinds(columns, get(oids), false);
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
