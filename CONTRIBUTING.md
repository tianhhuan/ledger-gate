# Contributing

Update [the OpenAPI contract](contracts/openapi.yaml) first when changing a public API. It is the source of truth for endpoint shapes. Regenerate frontend types with `npm --prefix frontend run gen:api` and run `ContractTest` locally.

Keep ledger business rules independent of gateway and admin concerns. `backend/ledger-core` has a framework-independent domain API and uses Vert.x only for its MySQL adapter. Keep money in integral minor units and preserve balanced, idempotent postings. Add new SQL migrations as new versions and preserve the original bytes of applied migrations.

Use Java 21, Maven 3.9 and Node.js 22.18 or later within the Node 22 line for the CI-equivalent frontend commands. From the repository root run:

```bash
npm --prefix frontend ci
npm --prefix frontend run type-check
npm --prefix frontend run build
(cd frontend && node --test tests/*.test.ts)
mvn -B -f backend/pom.xml -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=*Test,!LedgerMySqlTest,!PlatformHttpTest,!LedgerHttpTest,!Gateway*HttpTest,!GatewayMigrationsTest,!GatewayPhaseG4ATest,!GatewayPhaseG4BTest' test
```

For changes involving MySQL or Redis, run the relevant integration class against isolated test services using `IT_MYSQL_HOST`, `IT_MYSQL_PORT`, `IT_MYSQL_ADMIN_USER`, `IT_MYSQL_ADMIN_PASSWORD` and `IT_REDIS_URL`. The test environment provisions temporary MySQL schemas and accounts and namespaces Redis keys.

Open a focused pull request with the user-visible behavior, verification commands, and any API, migration or deployment impacts. Keep test payloads synthetic and redact secrets and raw traffic from reports.
