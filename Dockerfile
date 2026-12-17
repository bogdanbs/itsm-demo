# WildFly 42 (Jakarta EE 10) auf Java 21
FROM quay.io/wildfly/wildfly:42.0.0.Final-jdk21

# 1) PostgreSQL-Treiber als Modul installieren und Datasource konfigurieren
COPY --chown=jboss:root target/dependency/postgresql.jar /tmp/postgresql.jar
COPY --chown=jboss:root docker/configure.cli /tmp/configure.cli
RUN CS_DIR=/opt/jboss/wildfly/standalone/configuration/credstore \
 && /opt/jboss/wildfly/bin/elytron-tool.sh credential-store --create \
      --location "$CS_DIR/itsm-cs.cs" --password build-only \
      --add db-password --secret build-only \
 && CS_PASSWORD=build-only /opt/jboss/wildfly/bin/jboss-cli.sh --file=/tmp/configure.cli \
 && rm -rf "$CS_DIR" \
           /opt/jboss/wildfly/standalone/configuration/standalone_xml_history \
           /opt/jboss/wildfly/standalone/data \
           /opt/jboss/wildfly/standalone/log

# 2) Anwendung deployen (eigene Schicht: ändert sich bei jedem Build)
COPY --chown=jboss:root target/itsm-demo.war /opt/jboss/wildfly/standalone/deployments/

EXPOSE 8080
CMD ["/opt/jboss/wildfly/bin/standalone.sh", "-b", "0.0.0.0"]

ARG IMAGE_TAG=dev
ENV ITSM_IMAGE_TAG=$IMAGE_TAG
LABEL org.opencontainers.image.version=$IMAGE_TAG