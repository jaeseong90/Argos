/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Plan masking, plan signatures and the node table (docs/21 sections 2, 3.1 and 6, C-306). */
@Tag("req:C-306")
class PlanDocumentsTest {

  private static final int PG = SqlSignatures.dialect(Vendor.POSTGRESQL);
  private static final int MYSQL = SqlSignatures.dialect(Vendor.MYSQL);
  private static final int MSSQL = SqlSignatures.dialect(Vendor.SQLSERVER);
  private static final int ORACLE = SqlSignatures.dialect(Vendor.ORACLE);

  private static final String SENTINEL = "ARGOSSEED7731";

  static String pgPlan(String literal, double cost, long rows) {
    return "[{\"Plan\": {\"Node Type\": \"Nested Loop\", \"Total Cost\": "
        + cost
        + ", \"Plan Rows\": "
        + rows
        + ", \"Plans\": [{\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\","
        + " \"Index Name\": \"orders_pkey\", \"Index Cond\": \"(id = 42)\", \"Total Cost\": 8.3,"
        + " \"Plan Rows\": 1}, {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"customers\","
        + " \"Filter\": \"((email)::text = '"
        + literal
        + "'::text)\", \"Total Cost\": 120.5, \"Plan Rows\": 3}]}}]";
  }

  @Test
  @DisplayName(
      "T-SV-153a PostgreSQL JSON: Filter and Index Cond literals are masked, node kinds,"
          + " relations and index names are kept; the node table has the tree with costs and"
          + " row estimates")
  void postgresMask() {
    String masked = PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, pgPlan(SENTINEL, 130, 3), PG);
    assertThat(masked).isNotNull();
    assertThat(masked).doesNotContain(SENTINEL).doesNotContain("= 42");
    assertThat(masked).contains("Nested Loop", "orders_pkey", "customers");
    List<PlanDocuments.PlanNode> nodes = PlanDocuments.nodes(PlanFormat.POSTGRESQL_JSON, masked);
    assertThat(nodes).hasSize(3);
    assertThat(nodes.get(0).parentId()).isNull();
    assertThat(nodes.get(0).operation()).contains("Nested Loop");
    assertThat(nodes.get(1).parentId()).isEqualTo(nodes.get(0).id());
    assertThat(nodes.get(1).depth()).isEqualTo(1);
    assertThat(nodes).anySatisfy(n -> assertThat(n.index()).isEqualTo("orders_pkey"));
    assertThat(nodes).anySatisfy(n -> assertThat(n.object()).isEqualTo("customers"));
    assertThat(nodes.get(0).totalCost()).isEqualTo(130.0);
  }

  @Test
  @DisplayName(
      "T-SV-153b the plan signature is stable across literals, costs and row estimates, and"
          + " changes with the structure; an engine plan hash is used when given")
  void signatureStability() {
    String a = PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, pgPlan("a@b.c", 130, 3), PG);
    String b = PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, pgPlan("x@y.z", 999, 70), PG);
    long sa = PlanDocuments.signature(PlanFormat.POSTGRESQL_JSON, a, null);
    assertThat(sa).isNotZero();
    assertThat(PlanDocuments.signature(PlanFormat.POSTGRESQL_JSON, b, null)).isEqualTo(sa);
    String other =
        PlanDocuments.mask(
            PlanFormat.POSTGRESQL_JSON,
            pgPlan("a@b.c", 130, 3).replace("orders_pkey", "orders_created_idx"),
            PG);
    assertThat(PlanDocuments.signature(PlanFormat.POSTGRESQL_JSON, other, null)).isNotEqualTo(sa);
    assertThat(PlanDocuments.signature(PlanFormat.SQLSERVER_XML, "<x/>", "0x1A2B"))
        .isEqualTo(PlanDocuments.signature(PlanFormat.SQLSERVER_XML, "<y/>", "0x1A2B"));
  }

  @Test
  @DisplayName(
      "T-SV-153c MySQL attached_condition, Oracle predicates and SQL Server showplan values are"
          + " masked; a document that cannot be read is not kept")
  void otherEngines() {
    String mysql =
        "{\"query_block\": {\"select_id\": 1, \"cost_info\": {\"query_cost\": \"10.5\"},"
            + " \"table\": {\"table_name\": \"users\", \"access_type\": \"ALL\","
            + " \"attached_condition\": \"(`shop`.`users`.`email` = '"
            + SENTINEL
            + "')\"}}}";
    String m = PlanDocuments.mask(PlanFormat.MYSQL_JSON, mysql, MYSQL);
    assertThat(m).isNotNull().doesNotContain(SENTINEL).contains("users");
    String oracle =
        "[{\"ID\": 0, \"OPERATION\": \"SELECT STATEMENT\", \"COST\": 3}, {\"ID\": 1,"
            + " \"PARENT_ID\": 0, \"OPERATION\": \"TABLE ACCESS\", \"OPTIONS\": \"FULL\","
            + " \"OBJECT_NAME\": \"EMP\", \"FILTER_PREDICATES\": \"\\\"ENAME\\\"='"
            + SENTINEL
            + "'\"}]";
    String o = PlanDocuments.mask(PlanFormat.ORACLE_ROWS_JSON, oracle, ORACLE);
    assertThat(o).isNotNull().doesNotContain(SENTINEL).contains("EMP");
    String xml =
        "<ShowPlanXML><BatchSequence><Batch><Statements><StmtSimple StatementText=\"SELECT * FROM"
            + " t WHERE c = '"
            + SENTINEL
            + "'\"><QueryPlan><RelOp PhysicalOp=\"Clustered Index Scan\" EstimateRows=\"2\">"
            + "<ParameterList><ColumnReference Column=\"@p\" ParameterCompiledValue=\"'"
            + SENTINEL
            + "'\"/></ParameterList></RelOp></QueryPlan></StmtSimple></Statements></Batch>"
            + "</BatchSequence></ShowPlanXML>";
    String x = PlanDocuments.mask(PlanFormat.SQLSERVER_XML, xml, MSSQL);
    assertThat(x).isNotNull().doesNotContain(SENTINEL).contains("Clustered Index Scan");
    assertThat(PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, "[{\"Plan\": {", PG)).isNull();
    assertThat(PlanDocuments.mask(PlanFormat.SQLSERVER_XML, "<a b=\"unterminated", MSSQL)).isNull();
  }
}
