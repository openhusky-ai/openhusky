# `openhusky-session-jdbc`

Pure-JDBC `SessionStore` implementation for **PostgreSQL**, **MySQL**, **H2**, and any enterprise relational database via the `ServiceLoader`-extensible **`SqlDialect` SPI** — zero Spring, zero JPA/Hibernate, zero `openhusky-core` dependency (enforced by `SessionJdbcArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-jdbc</artifactId>
    <version>0.7.1</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.1`.)*

## Capabilities

- **Fenced & Optimistic CAS Session Writes**: Uses row-level `SELECT ... FOR UPDATE` inside a single JDBC transaction for atomic leaf advancement, `appendToLeafIfMatch(...)`, and strictly monotonic fencing epochs (`appendToLeafFenced(...)` throwing `StaleSessionWriteException` on split-brain writes).
- **O(window) Materialized Head & Snapshots**: Persists `BranchSnapshot` JSON (`head_snapshot_json`, including zero-DDL `ProfileChangeEntry` active profile state) for fast cold reloads and `ActiveSessionWindow` queries.
- **Built-in & Extensible `SqlDialect` SPI**:
  - Built-in `JdbcDialect`: `POSTGRESQL`, `MYSQL`, `H2` (auto-detected from `DataSource` metadata).
  - Enterprise dialects (Oracle, SQL Server, Dameng DM8, OceanBase, KingbaseES, etc.): implement `dev.openhusky.session.jdbc.SqlDialect` and register via `META-INF/services/dev.openhusky.session.jdbc.SqlDialect` or pass `.dialect(myDialect)`.
- **Versioned Flyway / Liquibase SQL Migrations** (select **one** flat sibling dialect directory — never the parent `META-INF/openhusky/sql/` root):
  - `classpath:META-INF/openhusky/sql/postgresql` (`V1__openhusky_session.sql`)
  - `classpath:META-INF/openhusky/sql/mysql` (`V1__openhusky_session.sql`)
  - `classpath:META-INF/openhusky/sql/generic` (`V1__openhusky_session.sql`, portable standard SQL)
- **Virtual-Thread Safe**: Never holds `synchronized` locks across database I/O.

## Quickstart

```java
import dev.openhusky.session.jdbc.JdbcSessionStore;

import javax.sql.DataSource;

JdbcSessionStore sessionStore = JdbcSessionStore.builder(dataSource)
        .tablePrefix("openhusky_")
        .schemaAutoInit(false) // Set true for local dev/tests; use V1__openhusky_session.sql via Flyway/Liquibase in prod
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .sessionStore(sessionStore)
        .build();
```

In Spring Boot, you can enable standalone JDBC session storage without enabling full multi-pod cluster mode:

```yaml
openhusky:
  session:
    store: JDBC
    jdbc:
      schema-auto-init: false
      table-prefix: openhusky_
```

## Testing

```bash
./mvnw -B -ntp test -pl cluster/openhusky-session-jdbc
```
