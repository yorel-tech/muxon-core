# Rules for this repository

These rules apply to everyone who changes this repository, people and AI agents alike.

## Tests

Every code change comes with both unit tests and integration tests, wherever possible, in the same pull
request as the change.

- **Unit tests** cover the new or changed logic, including the failure cases.
- **Integration tests** cover the behaviour across real boundaries, such as the API and the database.
- A bug fix includes a test that fails without the fix.
- When one kind of test is not possible, say which one and why in the pull request description.
- Run the tests you add or change before you open the pull request, and never disable a test to get a
  green build.
- Changes that touch only documentation or comments need no tests.

### Where tests go

| Kind | Location | Command |
|---|---|---|
| Unit | `src/test/java` of the module you change | `./gradlew test -x :integration-tests:test` |
| Integration | `integration-tests/src/test/java` | See [`dev-docs/integration-tests.md`](dev-docs/integration-tests.md) |
| CLI and Terraform provider, unit | next to the code in `clients/` | `cd clients && go test ./...` |
| CLI and Terraform provider, integration | `clients/test` | See [`clients/README.md`](clients/README.md) |

Pull request checks run only the unit tests. The integration tests run after a merge to `main` of
`muxon-enterprise`, every night, and on demand, so run the ones you add yourself.

## Database changes

During an upgrade on three servers, the services of the release before go on running on the new database. So a
migration must work with both releases:

- Do not drop or rename a table or column, change its type, or make it `NOT NULL`, while the release before uses it.
- A new column that is `NOT NULL` needs a default, because the old services do not fill it.
- To rename or remove something, add the new one first and stop using the old one. Drop it in the release after that,
  with the line `-- Unused since <version>: <why>` in the migration.

`MigrationRulesTest` checks this in the unit tests.

## Manual tests

When a change needs testing by hand, for example on a real hypervisor, a real network or a running console,
add it to [`MANUAL_TESTING.md`](https://github.com/yorel-tech/openspec/blob/main/MANUAL_TESTING.md) in
`yorel-tech/openspec` as part of the same work: what to test, the steps, the expected result and the pull
requests it covers. Pending manual tests do not block merging; they are run together later.
