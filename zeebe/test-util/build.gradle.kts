import buildlogic.filterMavenResources

plugins { id("buildlogic.server-conventions") }

tasks.named<ProcessResources>("processResources") {
  filterMavenResources(
    this,
    "testContainersResourceTokens",
    mapOf(
      "version.keycloak.container" to libs.versions.parent.keycloak.container.get(),
      "version.oracle-free.container" to libs.versions.parent.oracle.free.container.get(),
      "version.mssql-replication.container" to
        libs.versions.parent.mssql.replication.container.get(),
      "version.postgresql-replication.container" to
        libs.versions.parent.postgresql.replication.container.get(),
    ),
    matching = "zeebe-test-util-testcontainers.properties",
  )
}

dependencies {
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-protocol"))
  implementation(project(":camunda-security-protocol"))
  api(project(":zeebe-exporter-api"))
  implementation(project(":camunda-client-java"))
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.org.apache.logging.log4j.log4j.core)
  api(libs.org.msgpack.msgpack.core)
  implementation(libs.org.apache.commons.commons.lang3)
  implementation(project(":zeebe-bpmn-model"))
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.org.msgpack.jackson.dataformat.msgpack)
  api(libs.org.agrona.agrona)
  api(libs.junit.junit)
  api(libs.org.assertj.assertj.core)
  api(libs.org.springframework.spring.beans)
  api(libs.org.springframework.spring.core)
  api(libs.org.springframework.boot.spring.boot)
  implementation(libs.org.yaml.snakeyaml)
  api(libs.io.grpc.grpc.api)
  api(libs.io.netty.netty.handler)
  api(libs.io.netty.netty.transport)
  api(libs.io.netty.netty.common)
  api(libs.io.netty.netty.buffer)
  api(libs.org.awaitility.awaitility)
  api(libs.org.junit.jupiter.junit.jupiter.api)
  api(libs.org.junit.platform.junit.platform.commons)
  api(libs.org.testcontainers.testcontainers)
  api(libs.com.adobe.testing.s3mock.testcontainers)
  api(libs.org.testcontainers.testcontainers.elasticsearch)
  api(libs.org.testcontainers.testcontainers.jdbc)
  api(libs.org.testcontainers.testcontainers.postgresql)
  api(libs.org.testcontainers.testcontainers.oracle.free)
  api(libs.org.testcontainers.testcontainers.mariadb)
  api(libs.org.testcontainers.testcontainers.mysql)
  api(libs.org.testcontainers.testcontainers.mssqlserver)
  api(libs.com.github.dasniko.testcontainers.keycloak)
  api(libs.org.opensearch.opensearch.testcontainers)
  testImplementation(libs.co.elastic.clients.elasticsearch.rest5.client)
  testImplementation(libs.org.opensearch.client.opensearch.rest.client)
  api(libs.org.openjdk.jmh.jmh.core)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
}

description = "Zeebe Test Util"
