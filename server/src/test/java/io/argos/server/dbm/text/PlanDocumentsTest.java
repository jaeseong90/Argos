/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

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

  /**
   * A MySQL 8.4 {@code EXPLAIN FORMAT=JSON} document of format version 2 (captured from mysql:8.4
   * with {@code explain_json_format_version = 2}): a nested loop join of an index lookup and a
   * filtered index lookup, the literal {@code LITERAL} and the root cost {@code 0.7875}.
   */
  private static final String MYSQL_V2_JOIN =
      """
      {
        "query": "/* select#1 */ select `o`.`id` AS `id`,`c`.`name` AS `name` from `shop`.`orders` `o` join `shop`.`customers` `c` where ((`o`.`customer_id` = `c`.`id`) and (`c`.`region` = 'LITERAL') and (`o`.`amount` > 42.50))",
        "inputs": [
          {
            "alias": "c",
            "covering": false,
            "operation": "Index lookup on c using ix_customers_region (region='LITERAL'), with index condition: (c.region = 'LITERAL')",
            "index_name": "ix_customers_region",
            "table_name": "customers",
            "access_type": "index",
            "schema_name": "shop",
            "used_columns": ["id", "name", "region"],
            "estimated_rows": 1.0,
            "lookup_condition": "region='LITERAL'",
            "index_access_type": "index_lookup",
            "estimated_total_cost": 0.35,
            "pushed_index_condition": "(c.region = 'LITERAL')"
          },
          {
            "inputs": [
              {
                "alias": "o",
                "covering": false,
                "operation": "Index lookup on o using ix_orders_customer (customer_id=c.id)",
                "index_name": "ix_orders_customer",
                "table_name": "orders",
                "access_type": "index",
                "schema_name": "shop",
                "used_columns": ["id", "customer_id", "amount"],
                "estimated_rows": 1.25,
                "lookup_condition": "customer_id=c.id",
                "index_access_type": "index_lookup",
                "estimated_total_cost": 0.3541624993085861
              }
            ],
            "condition": "(o.amount > 42.50)",
            "operation": "Filter: (o.amount > 42.50)",
            "access_type": "filter",
            "estimated_rows": 0.4166249930858612,
            "estimated_total_cost": 0.3541624993085861
          }
        ],
        "join_type": "inner join",
        "operation": "Nested loop inner join",
        "query_type": "select",
        "access_type": "join",
        "estimated_rows": 0.4166249930858612,
        "join_algorithm": "nested_loop",
        "estimated_total_cost": 0.7875
      }
      """;

  /** The captured format 2 document with another literal and other estimates. */
  static String mysqlV2(String literal, String rootCost, String innerRows) {
    return MYSQL_V2_JOIN
        .replace("LITERAL", literal)
        .replace("0.7875", rootCost)
        .replace("\"estimated_rows\": 1.25", "\"estimated_rows\": " + innerRows);
  }

  @Test
  @Tag("req:C-306")
  @DisplayName(
      "T-SV-433a MySQL JSON plan format 2 (8.3+, the 9.x default): literals masked in"
          + " operation, conditions and the query text like format 1; the signature is the same"
          + " for other literals, costs and row estimates and changes with another access path;"
          + " the node table has the nested join (operation, table, index, rows, cost), also"
          + " with the query_plan wrapper")
  void mysqlFormat2() {
    String raw = mysqlV2(SENTINEL, "0.7875", "1.25");
    String m = PlanDocuments.mask(PlanFormat.MYSQL_JSON, raw, MYSQL);
    assertThat(m)
        .isNotNull()
        .doesNotContain(SENTINEL)
        .doesNotContain("42.50")
        .contains("ix_customers_region")
        .contains("Nested loop inner join");

    String other = PlanDocuments.mask(PlanFormat.MYSQL_JSON, mysqlV2("x", "12.5", "830"), MYSQL);
    assertThat(other).isNotNull();
    long sig = PlanDocuments.signature(PlanFormat.MYSQL_JSON, m, null);
    assertThat(PlanDocuments.signature(PlanFormat.MYSQL_JSON, other, null)).isEqualTo(sig);
    String scan =
        PlanDocuments.mask(
            PlanFormat.MYSQL_JSON,
            raw.replace(
                    "Index lookup on o using ix_orders_customer (customer_id=c.id)",
                    "Table scan on o")
                .replace("\"index_name\": \"ix_orders_customer\",", ""),
            MYSQL);
    assertThat(scan).isNotNull();
    assertThat(PlanDocuments.signature(PlanFormat.MYSQL_JSON, scan, null)).isNotEqualTo(sig);

    List<PlanDocuments.PlanNode> nodes = PlanDocuments.nodes(PlanFormat.MYSQL_JSON, m);
    assertThat(nodes).hasSize(4);
    PlanDocuments.PlanNode root = nodes.get(0);
    assertThat(root.operation()).isEqualTo("Nested loop inner join");
    assertThat(root.parentId()).isNull();
    assertThat(root.depth()).isZero();
    assertThat(root.totalCost()).isEqualTo(0.7875);
    assertThat(root.estimatedRows()).isCloseTo(0.4166, within(1e-3));
    PlanDocuments.PlanNode customers = nodes.get(1);
    assertThat(customers.operation()).startsWith("Index lookup on c using ix_customers_region");
    assertThat(customers.operation()).doesNotContain(SENTINEL);
    assertThat(customers.object()).isEqualTo("customers");
    assertThat(customers.index()).isEqualTo("ix_customers_region");
    assertThat(customers.estimatedRows()).isEqualTo(1.0);
    assertThat(customers.totalCost()).isEqualTo(0.35);
    assertThat(customers.parentId()).isEqualTo(0);
    assertThat(customers.detail()).isNotNull().doesNotContain(SENTINEL);
    PlanDocuments.PlanNode filter = nodes.get(2);
    assertThat(filter.operation()).startsWith("Filter:").doesNotContain("42.50");
    assertThat(filter.depth()).isEqualTo(1);
    PlanDocuments.PlanNode orders = nodes.get(3);
    assertThat(orders.object()).isEqualTo("orders");
    assertThat(orders.index()).isEqualTo("ix_orders_customer");
    assertThat(orders.estimatedRows()).isEqualTo(1.25);
    assertThat(orders.parentId()).isEqualTo(2);
    assertThat(orders.depth()).isEqualTo(2);

    String wrapped =
        "{\"query\": \"select 1\", \"query_plan\": "
            + mysqlV2(SENTINEL, "0.7875", "1.25")
            + ", \"query_type\": \"select\", \"json_schema_version\": \"2.0\"}";
    String mw = PlanDocuments.mask(PlanFormat.MYSQL_JSON, wrapped, MYSQL);
    assertThat(mw).isNotNull().doesNotContain(SENTINEL);
    List<PlanDocuments.PlanNode> wrappedNodes = PlanDocuments.nodes(PlanFormat.MYSQL_JSON, mw);
    assertThat(wrappedNodes).hasSize(4);
    assertThat(wrappedNodes.get(0).operation()).isEqualTo("Nested loop inner join");
    assertThat(wrappedNodes.get(3).index()).isEqualTo("ix_orders_customer");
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
