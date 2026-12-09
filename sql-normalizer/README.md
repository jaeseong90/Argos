# sql-normalizer

The SQL normalizer shared by the agent and the server (ADR-0011 C-297): `SqlTokenizer` reads a
statement into tokens, `SqlNormalizer` replaces every literal with `?` (comments and whitespace
collapse, `IN (?, ?)` and multi-row `VALUES` collapse, `sql.max-length` cut, a character-read budget,
`<unparsed>` on any failure or ambiguity, `NORM_VERSION` 1) and `SqlDialect` holds the per-vendor
reading rules (`"..."`, backslashes, `#`, `--`, `[...]`, `$`).

- Gradle project: `:sql-normalizer` (Java 8 bytecode, `argos.java-agent`, no dependencies)
- Java package: `io.argos.sql`
- Users: the agent (`agent-core` `io.argos.agent.core.sql`: `SqlIds`, `BindParameterCapturer`,
  `JdbcUrlParser`, `DbIdentity`), shipped relocated as `io.argos.agent.shaded.io.argos.sql`
  (`AgentShading.RELOCATED_PACKAGES`); the server (Database Monitoring query signatures and masked
  query texts, docs/21 section 2), unrelocated.
- Design: [10 §9.4](../docs/10-agent-design.md) (rules, dialects C-183, budget DSN-10-17),
  [21 section 2](../docs/21-database-monitoring.md) (query signature),
  [ADR-0011 C-297](../docs/adr/0011-integrated-monitoring.md).

The output for a given input, dialect and option set must not change without a new `NORM_VERSION`:
the agent's dictionary ids (`sql_id`) and the server's query signatures are hashes of it (D-22).

## Tests

| Where | What |
|---|---|
| `src/test/java/io/argos/sql/SqlNormalizerTest.java` | rules per literal form and dialect, PII seeds (T-SEC-35a..f) |
| `src/test/java/io/argos/sql/SqlNormalizerBudgetTest.java` | character-read budget, worst-case 64 KiB inputs (T-AG-034, T-SEC-35) |
| `agent/agent-core` `NormalizationCasesTest` | the 50 fixed cases of `src/test/resources/sql/normalization-cases.yaml` through the normalizer and the agent's SQL id cache (T-ACC-22) |
| `agent/agent-core` `SqlNormalizerTimingIntegrationTest` | the 1 ms budget measured (`:agent:agent-core:integrationTest`) |

```
./gradlew :sql-normalizer:check
```
