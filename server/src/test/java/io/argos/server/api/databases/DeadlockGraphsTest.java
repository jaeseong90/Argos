/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The SQL Server deadlock wait-for graph read from the stored masked report (ADR-0011 C-306). */
@Tag("req:C-306")
class DeadlockGraphsTest {

  /**
   * A system_health xml_deadlock_report as the core stores it: the statement texts already
   * normalized (literals ?), two sessions updating two rows of one table in opposite order.
   */
  static final String REPORT =
      """
      <event name="xml_deadlock_report" package="sqlserver" timestamp="2026-12-09T09:00:00.123Z">
        <data name="xml_report"><type name="xml" package="package0"/><value>
        <deadlock>
          <victim-list>
            <victimProcess id="process27b9b0e2ca8"/>
          </victim-list>
          <process-list>
            <process id="process27b9b0e2ca8" taskpriority="0" logused="300"
                waitresource="KEY: 5:72057594043695104 (8194443284a0)" waittime="1834"
                ownerId="10342" transactionname="user_transaction" lockMode="U" schedulerid="2"
                kpid="7512" status="suspended" spid="55" sbid="0" ecid="0" priority="0"
                trancount="2" clientapp="order-api" hostname="app-1" hostpid="4321"
                loginname="shop_app" isolationlevel="read committed (2)" xactid="10342"
                currentdb="5" currentdbname="shop" lockTimeout="4294967295">
              <executionStack>
                <frame procname="adhoc" line="1" stmtstart="38"
                    sqlhandle="0x0200000052a1d7">UPDATE lock_a SET v = v + ? WHERE id = ?</frame>
              </executionStack>
              <inputbuf>
                UPDATE lock_a SET v = v + ? WHERE id = ?
              </inputbuf>
            </process>
            <process id="process27b9b0e3468" taskpriority="0" logused="300"
                waitresource="KEY: 5:72057594043695104 (61a06abd401c)" waittime="2001"
                ownerId="10343" transactionname="user_transaction" lockMode="U" schedulerid="1"
                kpid="9001" status="suspended" spid="56" sbid="0" ecid="0" priority="0"
                trancount="2" clientapp="billing-batch" hostname="app-2" hostpid="999"
                loginname="shop_batch" isolationlevel="read committed (2)" xactid="10343"
                currentdb="5" currentdbname="shop" lockTimeout="4294967295">
              <executionStack>
                <frame procname="adhoc" line="1">UPDATE lock_a SET v = v - ? WHERE id = ?</frame>
              </executionStack>
              <inputbuf>UPDATE lock_a SET v = v - ? WHERE id = ?</inputbuf>
            </process>
          </process-list>
          <resource-list>
            <keylock hobtid="72057594043695104" dbid="5" objectname="shop.dbo.lock_a"
                indexname="PK__lock_a__3213E83F" id="lock27b8f0a7b00" mode="X"
                associatedObjectId="72057594043695104">
              <owner-list>
                <owner id="process27b9b0e3468" mode="X"/>
              </owner-list>
              <waiter-list>
                <waiter id="process27b9b0e2ca8" mode="U" requestType="wait"/>
              </waiter-list>
            </keylock>
            <keylock hobtid="72057594043695104" dbid="5" objectname="shop.dbo.lock_a"
                indexname="PK__lock_a__3213E83F" id="lock27b8f0a9180" mode="X"
                associatedObjectId="72057594043695104">
              <owner-list>
                <owner id="process27b9b0e2ca8" mode="X"/>
              </owner-list>
              <waiter-list>
                <waiter id="process27b9b0e3468" mode="U" requestType="wait"/>
              </waiter-list>
            </keylock>
          </resource-list>
        </deadlock>
        </value></data>
      </event>
      """;

  private static final List<DbmViews.DeadlockProcess> PARTICIPANTS =
      List.of(
          new DbmViews.DeadlockProcess(
              "55",
              true,
              "shop",
              "shop_app",
              "order-api",
              "KEY: 5:72057594043695104 (8194443284a0)",
              "U",
              "1234567890",
              "UPDATE lock_a SET v = v + ? WHERE id = ?"),
          new DbmViews.DeadlockProcess(
              "56",
              false,
              "shop",
              "shop_batch",
              "billing-batch",
              "KEY: 5:72057594043695104 (61a06abd401c)",
              "U",
              null,
              null));

  @Test
  @DisplayName(
      "T-SV-449a the SQL Server deadlock graph: victims and survivors, two processes with"
          + " session, database, login, application, wait resource and time, lock mode,"
          + " isolation level and statement (signature from the participants, else the masked"
          + " input buffer), two key locks with owners and waiters, and the two edges of the"
          + " cycle")
  void twoProcessesTwoKeyLocks() {
    DeadlockGraphs.Graph g = DeadlockGraphs.parse(REPORT, false, PARTICIPANTS);
    assertThat(g).isNotNull();
    assertThat(g.truncated()).isFalse();
    assertThat(g.victims()).containsExactly("process27b9b0e2ca8");
    assertThat(g.survivors()).containsExactly("process27b9b0e3468");
    assertThat(g.processes()).hasSize(2);
    DeadlockGraphs.GraphProcess victim = g.processes().get(0);
    assertThat(victim.id()).isEqualTo("process27b9b0e2ca8");
    assertThat(victim.sessionId()).isEqualTo("55");
    assertThat(victim.victim()).isTrue();
    assertThat(victim.database()).isEqualTo("shop");
    assertThat(victim.login()).isEqualTo("shop_app");
    assertThat(victim.application()).isEqualTo("order-api");
    assertThat(victim.waitResource()).isEqualTo("KEY: 5:72057594043695104 (8194443284a0)");
    assertThat(victim.waitTimeMs()).isEqualTo(1834L);
    assertThat(victim.lockMode()).isEqualTo("U");
    assertThat(victim.isolationLevel()).isEqualTo("read committed (2)");
    assertThat(victim.transactionName()).isEqualTo("user_transaction");
    assertThat(victim.signature()).isEqualTo("1234567890");
    assertThat(victim.text()).isEqualTo("UPDATE lock_a SET v = v + ? WHERE id = ?");
    DeadlockGraphs.GraphProcess survivor = g.processes().get(1);
    assertThat(survivor.victim()).isFalse();
    assertThat(survivor.sessionId()).isEqualTo("56");
    assertThat(survivor.signature()).isNull();
    // No normalized text for this participant: the masked input buffer, whitespace collapsed.
    assertThat(survivor.text()).isEqualTo("UPDATE lock_a SET v = v - ? WHERE id = ?");
    assertThat(g.resources()).hasSize(2);
    DeadlockGraphs.GraphResource first = g.resources().get(0);
    assertThat(first.id()).isEqualTo("lock27b8f0a7b00");
    assertThat(first.type()).isEqualTo("keylock");
    assertThat(first.object()).isEqualTo("shop.dbo.lock_a");
    assertThat(first.index()).isEqualTo("PK__lock_a__3213E83F");
    assertThat(first.mode()).isEqualTo("X");
    assertThat(first.owners())
        .containsExactly(new DeadlockGraphs.GraphHolder("process27b9b0e3468", "X", null));
    assertThat(first.waiters())
        .containsExactly(new DeadlockGraphs.GraphHolder("process27b9b0e2ca8", "U", "wait"));
    assertThat(g.edges())
        .containsExactly(
            new DeadlockGraphs.GraphEdge(
                "process27b9b0e2ca8", "lock27b8f0a7b00", "process27b9b0e3468", "U", "X"),
            new DeadlockGraphs.GraphEdge(
                "process27b9b0e3468", "lock27b8f0a9180", "process27b9b0e2ca8", "U", "X"));
  }

  @Test
  @DisplayName(
      "T-SV-449b no graph, never an error: a cut report, a malformed document, a report that is"
          + " not a SQL Server deadlock document (another engine's text) and no report")
  void noGraph() {
    assertThat(DeadlockGraphs.parse(REPORT, true, PARTICIPANTS)).isNull();
    assertThat(DeadlockGraphs.parse(REPORT.substring(0, REPORT.length() / 2), false, List.of()))
        .isNull();
    assertThat(DeadlockGraphs.parse("<deadlock><process-list><process id=", false, List.of()))
        .isNull();
    assertThat(
            DeadlockGraphs.parse(
                "LATEST DETECTED DEADLOCK\n------------------------\n*** (1) TRANSACTION:",
                false,
                List.of()))
        .isNull();
    assertThat(DeadlockGraphs.parse(null, false, List.of())).isNull();
    assertThat(DeadlockGraphs.parse("<deadlock></deadlock>", false, List.of())).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-449c XXE: a document type declaration (external entity, parameter entity, entity"
          + " expansion) is refused: no graph, nothing read from the file system or network")
  void xxeRefused() {
    String external =
        "<?xml version=\"1.0\"?><!DOCTYPE deadlock [<!ENTITY xxe SYSTEM"
            + " \"file:///etc/passwd\">]><deadlock><process-list><process id=\"p1\""
            + " spid=\"55\" loginname=\"&xxe;\"/></process-list></deadlock>";
    assertThat(DeadlockGraphs.parse(external, false, List.of())).isNull();
    String parameter =
        "<!DOCTYPE deadlock [<!ENTITY % p SYSTEM \"http://127.0.0.1:1/x.dtd\"> %p;]>"
            + "<deadlock><process-list><process id=\"p1\"/></process-list></deadlock>";
    assertThat(DeadlockGraphs.parse(parameter, false, List.of())).isNull();
    String billion =
        "<!DOCTYPE deadlock [<!ENTITY a \"aaaaaaaaaa\"><!ENTITY b \"&a;&a;&a;&a;&a;&a;\">]>"
            + "<deadlock><process-list><process id=\"p1\" loginname=\"&b;\"/></process-list>"
            + "</deadlock>";
    assertThat(DeadlockGraphs.parse(billion, false, List.of())).isNull();
    // An undeclared entity without a DOCTYPE is not well-formed: no graph either.
    assertThat(
            DeadlockGraphs.parse(
                "<deadlock><process-list><process id=\"p1\" loginname=\"&x;\"/></process-list>"
                    + "</deadlock>",
                false,
                List.of()))
        .isNull();
  }

  @Test
  @DisplayName(
      "T-SV-449d caps: 40 processes and 70 resources keep 32 and 64 with truncated; a waiter"
          + " that also owns the resource draws no self edge")
  void caps() {
    StringBuilder b = new StringBuilder("<deadlock><victim-list><victimProcess id=\"p0\"/>");
    b.append("</victim-list><process-list>");
    for (int i = 0; i < 40; i++) {
      b.append("<process id=\"p").append(i).append("\" spid=\"").append(100 + i).append("\"/>");
    }
    b.append("</process-list><resource-list>");
    for (int i = 0; i < 70; i++) {
      b.append("<pagelock id=\"r")
          .append(i)
          .append("\" mode=\"X\"><owner-list><owner id=\"p")
          .append(i % 40)
          .append("\" mode=\"X\"/></owner-list><waiter-list><waiter id=\"p")
          .append(i % 40)
          .append("\" mode=\"S\" requestType=\"convert\"/><waiter id=\"p")
          .append((i + 1) % 40)
          .append("\" mode=\"S\" requestType=\"wait\"/></waiter-list></pagelock>");
    }
    b.append("</resource-list></deadlock>");
    DeadlockGraphs.Graph g = DeadlockGraphs.parse(b.toString(), false, List.of());
    assertThat(g).isNotNull();
    assertThat(g.processes()).hasSize(DeadlockGraphs.MAX_PROCESSES);
    assertThat(g.resources()).hasSize(DeadlockGraphs.MAX_RESOURCES);
    assertThat(g.truncated()).isTrue();
    assertThat(g.victims()).containsExactly("p0");
    assertThat(g.edges()).hasSize(DeadlockGraphs.MAX_RESOURCES);
    assertThat(g.edges()).allSatisfy(e -> assertThat(e.waiter()).isNotEqualTo(e.owner()));
  }
}
