# Azure reference deployment image (covia#752).
#
# The published venue image plus what the reference deployment needs and the
# image leaves out: the covia-sql module and a PostgreSQL JDBC driver, for the
# Azure Database for PostgreSQL connection, and the Application Insights Java
# agent, which the container starts with when APPLICATIONINSIGHTS_CONNECTION_STRING
# is set. No venue code changes.
#
# Built in ACR by setup.sh (az acr build); every input is pinned:
#   BASE_IMAGE         ghcr.io/covia-ai/covia@sha256:<digest>
#   SQL_MODULE_URL     the covia-sql module jar from the release built from the
#                      same commit as BASE_IMAGE
#   SQL_MODULE_SHA256  that jar's published .sha256

ARG BASE_IMAGE
FROM ${BASE_IMAGE}

ARG SQL_MODULE_URL
ARG SQL_MODULE_SHA256
ARG PG_JDBC_VERSION=42.7.15
ARG PG_JDBC_SHA256=9776fca62dfc84f312d5c1aff9791f6f3cf56d518a8eca4a3a8dca7a95ef8881
ARG AI_AGENT_VERSION=3.7.10
ARG AI_AGENT_SHA256=93a70c8f5d364c7e777f6c4d1b235dba91aef8448bd3fa94359f1d7f3e2eb0ec

USER root
RUN set -eu; \
    test -n "${SQL_MODULE_URL}" && test -n "${SQL_MODULE_SHA256}"; \
    mkdir -p /app/modules /app/lib; \
    curl -fsSL -o /app/modules/covia-sql-module.jar "${SQL_MODULE_URL}"; \
    echo "${SQL_MODULE_SHA256}  /app/modules/covia-sql-module.jar" | sha256sum -c -; \
    curl -fsSL -o /app/lib/postgresql.jar \
      "https://repo1.maven.org/maven2/org/postgresql/postgresql/${PG_JDBC_VERSION}/postgresql-${PG_JDBC_VERSION}.jar"; \
    echo "${PG_JDBC_SHA256}  /app/lib/postgresql.jar" | sha256sum -c -; \
    mkdir -p /app/agent; \
    curl -fsSL -o /app/agent/applicationinsights-agent.jar \
      "https://repo1.maven.org/maven2/com/microsoft/azure/applicationinsights-agent/${AI_AGENT_VERSION}/applicationinsights-agent-${AI_AGENT_VERSION}.jar"; \
    echo "${AI_AGENT_SHA256}  /app/agent/applicationinsights-agent.jar" | sha256sum -c -; \
    chown -R appuser:appgroup /app/modules /app/lib /app/agent
USER appuser

# The JDBC driver goes on the application classpath, where DriverManager finds
# it for the SQL module (`-jar` would ignore -cp, so name the main class).
# The Application Insights agent is attached only when its connection string is
# set, so the image also runs without it. Arguments are forwarded to MainVenue
# as in the base image.
ENTRYPOINT ["sh", "-c", "AGENT=; [ -n \"${APPLICATIONINSIGHTS_CONNECTION_STRING:-}\" ] && AGENT=-javaagent:/app/agent/applicationinsights-agent.jar; exec java $AGENT $JAVA_OPTS -cp '/app/covia.jar:/app/lib/*' covia.venue.MainVenue \"$@\"", "--"]
