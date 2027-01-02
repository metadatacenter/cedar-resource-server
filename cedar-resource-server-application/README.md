# CEDAR Resource Server

Deployable Dropwizard application module for `cedar-resource-server`.

For normal development, start the service with `cedarcli native start microservice resource`
(or `cedarcli native start all`). To launch the shaded JAR directly with Java 21 and the CEDAR
native profile loaded:

```bash
java \
  -jar "$CEDAR_HOME/cedar-resource-server/cedar-resource-server-application/target/cedar-resource-server-application-*.jar" \
  server \
  "$CEDAR_HOME/cedar-resource-server/cedar-resource-server-application/src/main/resources/config.yml"
```

Default local ports:

- Application: `http://127.0.0.1:9007/`
- Admin (health check at `/healthcheck`): `http://127.0.0.1:9107/`

See the [CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md)
for full setup, build, and runtime instructions.
