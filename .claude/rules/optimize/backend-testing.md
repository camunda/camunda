---
paths:
- "optimize/backend/src/test/**"
- "optimize/backend/src/it/**"
- "optimize/upgrade/src/test/**"
- "optimize/upgrade/src/it/**"
---

# Optimize backend tests

`optimize/backend/TESTING.md` is partly outdated: it still describes the C7 engine and Tomcat. The
CI job in `.github/workflows/ci-optimize.yml` is the reference for how tests actually run.

- Unit tests live in `backend/src/test/java` and run with the default Maven build.
- Integration tests live in `backend/src/it/java`. They only compile and run with the `ccsm-it`
  profile, and they extend `AbstractCCSMIT`, which tags them `ccsm-test`.
- ITs need a running database. Start one, then pick it with `-Ddatabase.type` for backend ITs and
  `CAMUNDA_OPTIMIZE_DATABASE` for upgrade ITs:

  ```bash
  ./mvnw verify -f optimize/pom.xml -pl backend -Pccsm-it -Dskip.docker -Dskip.fe.build \
    -Dit.test.includedGroups=ccsm-test -Ddatabase.type=elasticsearch -Dit.test=MyFeatureIT
  ```
- Behaviour that touches the database must pass against both `elasticsearch` and `opensearch`. CI
  runs both, each with `optimize.security.csl.enabled` on and off.

