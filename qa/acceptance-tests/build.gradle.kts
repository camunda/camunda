import buildlogic.projectArtifact
import buildlogic.ArtifactKind
import java.time.Duration
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions

plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.docker-image-test-conventions")
  id("buildlogic.integration-test-module-conventions")
  id("buildlogic.test-jar-conventions")
}

dependencies {
  testImplementation(project(":zeebe-micrometer"))
  testImplementation(project(":zeebe-workflow-engine"))
  testImplementation(project(":camunda-cluster"))
  testImplementation(libs.org.jspecify.jspecify)
  testImplementation(project(":camunda-authentication"))
  testImplementation(project(":camunda-search-client-reader"))
  testImplementation(project(":webapps-schema"))
  testImplementation(project(":webapps-backup"))
  testImplementation(project(":zeebe-broker"))
  testImplementation(project(":zeebe-cluster-config-api"))
  testImplementation(project(":zeebe-cluster-config-openapi"))
  testImplementation(project(":zeebe-broker-client"))
  testImplementation(project(":zeebe-protocol"))
  testImplementation(project(":zeebe-bpmn-model"))
  testImplementation(libs.org.camunda.bpm.model.camunda.xml.model)
  testImplementation(libs.org.camunda.bpm.model.camunda.dmn.model)
  testImplementation(project(":camunda-client-java"))
  testImplementation(project(":zeebe-auth"))
  testImplementation(project(":camunda-gateway-model"))
  testImplementation(project(":zeebe-util"))
  testImplementation(project(":dynamic-node-id-provider"))
  testImplementation(project(":zeebe-qa-util"))
  testImplementation(project(":camunda-qa-util"))
  testImplementation(project(":zeebe-test-util"))
  testImplementation(project(":zeebe-scheduler"))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(project(":camunda-schema-manager"))
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.com.ibm.icu.icu4j)
  testImplementation(libs.software.amazon.awssdk.s3)
  testImplementation(libs.software.amazon.awssdk.sdk.core)
  testImplementation(libs.software.amazon.awssdk.regions)
  testImplementation(libs.org.jeasy.easy.random.core)
  testImplementation(libs.org.springframework.boot.spring.boot)
  testImplementation(libs.org.springframework.boot.spring.boot.test)
  testImplementation(libs.org.springframework.boot.spring.boot.autoconfigure)
  testImplementation(libs.org.springframework.boot.spring.boot.test.autoconfigure)
  testImplementation(libs.org.springframework.spring.context)
  testImplementation(libs.org.springframework.spring.web)
  testImplementation(libs.org.springframework.spring.core)
  testImplementation(libs.org.springframework.spring.tx)
  testImplementation(libs.org.slf4j.slf4j.api)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.wiremock.wiremock.standalone)
  testImplementation(libs.org.springframework.spring.beans)
  testImplementation(libs.org.springframework.spring.jdbc)
  testImplementation(libs.org.springframework.boot.spring.boot.starter.data.jdbc) {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  }
  testImplementation("org.springframework.boot:spring-boot-data-jdbc-test")
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(project(":camunda-zeebe"))
  testImplementation(libs.com.fasterxml.jackson.core.jackson.core)
  testImplementation(libs.com.fasterxml.jackson.core.jackson.databind)
  testImplementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  testImplementation(libs.io.modelcontextprotocol.sdk.mcp.core)
  testImplementation(libs.io.micrometer.micrometer.core)
  testImplementation(libs.io.opentelemetry.opentelemetry.api)
  testImplementation(libs.io.opentelemetry.opentelemetry.sdk.testing)
  testImplementation("io.opentelemetry:opentelemetry-sdk-trace")
  testImplementation(project(":camunda-search-domain"))
  testImplementation(project(":camunda-search-client"))
  testImplementation(project(":camunda-search-client-query-transformer"))
  testImplementation(project(":camunda-spring-utils"))
  testImplementation(project(":camunda-security-core"))
  testImplementation(project(":camunda-security-protocol"))
  testImplementation(libs.io.camunda.security.library.api)
  testImplementation(libs.io.camunda.security.library.spring.boot.starter)
  testImplementation(libs.io.camunda.security.library.validation)
  testImplementation(project(":zeebe-exporter-test"))
  testImplementation(project(":zeebe-exporter-api"))
  testImplementation(project(":zeebe-exporter-filter"))
  testImplementation(project(":rdbms-exporter"))
  testImplementation(project(":camunda-db-rdbms"))
  testImplementation(project(":camunda-db-rdbms-schema"))
  testImplementation(project(":zeebe-protocol-test-util"))
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.postgresql)
  testImplementation(libs.org.testcontainers.testcontainers.mssqlserver)
  testImplementation(libs.org.testcontainers.testcontainers.mysql)
  testImplementation(libs.org.testcontainers.testcontainers.mariadb)
  testImplementation(libs.org.testcontainers.testcontainers.oracle.free)
  testImplementation(libs.org.testcontainers.testcontainers.elasticsearch)
  testImplementation(libs.co.elastic.clients.elasticsearch.rest5.client)
  testImplementation(libs.org.apache.httpcomponents.httpcore)
  testImplementation(libs.org.apache.httpcomponents.client5.httpclient5)
  testImplementation(libs.org.apache.httpcomponents.core5.httpcore5)
  testImplementation(libs.org.testcontainers.testcontainers.jdbc)
  testImplementation(libs.com.zaxxer.hikaricp)
  testImplementation(libs.com.h2database.h2)
  testImplementation(libs.org.postgresql.postgresql)
  testImplementation(libs.org.mariadb.jdbc.mariadb.java.client)
  testImplementation(libs.com.mysql.mysql.connector.j)
  testImplementation(libs.com.oracle.database.jdbc.ojdbc8)
  testImplementation(libs.com.microsoft.sqlserver.mssql.jdbc)
  testImplementation(libs.com.github.docker.java.docker.java.api)
  testImplementation(project(":zeebe-elasticsearch-exporter"))
  testImplementation(project(":zeebe-opensearch-exporter"))
  testImplementation(libs.co.elastic.clients.elasticsearch.java)
  testImplementation(project(":camunda-search-client-connect"))
  testImplementation(project(":camunda-testcontainer"))
  testImplementation(project(":camunda-exporter"))
  testImplementation(project(":debug-cli"))
  testImplementation(libs.info.picocli.picocli)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.org.opensearch.client.opensearch.java)
  testImplementation(libs.org.opensearch.opensearch.testcontainers)
  testImplementation(project(":zeebe-gateway-rest"))
  testImplementation(libs.org.agrona.agrona)
  testImplementation(libs.io.github.openfeign.feign.core)
  testImplementation(libs.org.apache.commons.commons.lang3)
  testImplementation(project(":zeebe-backup-store-azure"))
  testImplementation(libs.org.junit.platform.junit.platform.commons)
  testImplementation(libs.com.auth0.java.jwt)
  testImplementation(libs.com.nimbusds.nimbus.jose.jwt)
  testImplementation(libs.io.netty.netty.handler)
  testImplementation(libs.org.scala.lang.scala.library)
  testImplementation(libs.com.github.dasniko.testcontainers.keycloak)
  testImplementation(libs.org.keycloak.keycloak.client.common.synced)
  testImplementation(libs.org.keycloak.keycloak.admin.client)
  testImplementation(project(":configuration"))
  testImplementation(libs.org.testcontainers.testcontainers.localstack)
  testImplementation(libs.eu.rekawek.toxiproxy.toxiproxy.java)
  testImplementation(libs.org.testcontainers.testcontainers.toxiproxy)
}

description = "Camunda QA Acceptance Tests"

configurations.named("testRuntimeClasspath") {
  exclude(group = "org.apache.logging.log4j", module = "log4j-to-slf4j")
}

tasks.withType<Test>().configureEach {
  timeout.set(Duration.ofSeconds(10_800))
}

testJvmHeap.set("3g")

// Mirrors the Maven failsafe base <excludedGroups> in qa/acceptance-tests/pom.xml: these tag
// groups are owned by dedicated CI shards (rdbms, multi-db, compatibility, nightly, and
// async-repl) and must not run in the root acceptance suite. Mutating the existing
// JUnitPlatformOptions (rather than calling useJUnitPlatform again) preserves the
// performance/strace/container exclusions set by server-conventions and
// docker-image-test-conventions.
val rootExcludedTags =
  arrayOf(
    "rdbms",
    "rdbms-aurora",
    "rdbms-aurora-mysql",
    "multi-db-test",
    "compatibility-test",
    "dl-nightly",
    "async-repl",
  )

val failsafeTimeout =
  providers.systemProperty("failsafe.timeout")
    .map(String::toLong)
    .orElse(960L)
    .map { Duration.ofSeconds(it) }

tasks.named<Test>("it") {
  timeout.set(failsafeTimeout)

  // Match the Maven QA parent's Failsafe include patterns exactly.
  setIncludes(
    setOf(
      "**/IT*.class",
      "**/*IT.class",
      "**/*ITCase.class",
      "**/Test*.class",
      "**/*Test.class",
      "**/*Tests.class",
      "**/*TestCase.class",
    )
  )
  (options as JUnitPlatformOptions).excludeTags(*rootExcludedTags)
}

tasks.named<Test>("dockerIt") {
  timeout.set(failsafeTimeout)
  // Keep nightly container tests (e.g. SecondaryStorageRollingUpdateIT) out of the root dockerIt.
  (options as JUnitPlatformOptions).excludeTags(*rootExcludedTags)
}

val allItPatterns =
  arrayOf(
    "**/IT*.class",
    "**/*IT.class",
    "**/*ITCase.class",
    "**/Test*.class",
    "**/*Test.class",
    "**/*Tests.class",
    "**/*TestCase.class",
  )
val physicalTenantIdentityPatterns =
  arrayOf(
    "**/io/camunda/it/auth/**",
    "**/io/camunda/it/identity/**",
    "**/io/camunda/it/csrf/**",
    "**/io/camunda/it/logout/**",
    "**/io/camunda/it/oidc/**",
  )

fun Test.configureAcceptanceProfile(
  includePatterns: Array<String>,
  includeTags: Array<String>,
  excludeTags: Array<String>,
  exclusions: Array<String> = emptyArray(),
  preferredExtension: String? = "multi-db",
  systemProperties: Map<String, String> = emptyMap(),
) {
  group = "verification"
  dependsOn("testClasses")
  testClassesDirs = sourceSets["test"].output.classesDirs
  classpath = sourceSets["test"].runtimeClasspath
  include(*includePatterns)
  exclude(*exclusions)
  val junitOptions = options as JUnitPlatformOptions
  junitOptions.includeTags(*includeTags)
  junitOptions.excludeTags(*excludeTags)
  preferredExtension?.let { systemProperty("camunda.test.preferred.extension", it) }
  systemProperties.forEach { (name, value) -> systemProperty(name, value) }
}

tasks.register<Test>("itMultiDb") {
  description = "Runs the Maven multi-db-test acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("multi-db-test"),
    excludeTags = arrayOf("rdbms", "history"),
    exclusions =
      arrayOf(
        "**/io/camunda/it/auth/**",
        "**/io/camunda/it/identity/**",
        "**/io/camunda/it/csrf/**",
        "**/io/camunda/it/logout/**",
        "**/io/camunda/it/oidc/**",
        "**/*$*.class",
      ),
  )
}

tasks.register<Test>("itHistory") {
  description = "Runs the Maven history acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("history"),
    excludeTags = arrayOf("rdbms"),
  )
}

tasks.register<Test>("itIdentity") {
  description = "Runs the Maven identity-tests acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = physicalTenantIdentityPatterns,
    includeTags = arrayOf("multi-db-test"),
    excludeTags = arrayOf("rdbms", "history"),
    exclusions = arrayOf("**/*$*.class"),
  )
}

tasks.register<Test>("itRdbms") {
  description = "Runs the Maven rdbms acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("rdbms"),
    excludeTags =
      arrayOf(
        "rdbms-aurora",
        "rdbms-aurora-mysql",
        "multi-db-test",
        "compatibility-test",
        "history",
      ),
    preferredExtension = null,
  )
}

tasks.register<Test>("itRdbmsOracle") {
  description = "Runs the Maven rdbms-oracle acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("rdbms-oracle"),
    excludeTags = arrayOf("multi-db-test", "compatibility-test", "history"),
    exclusions = arrayOf("**/*$*.class"),
    preferredExtension = null,
  )
}

tasks.register<Test>("itAsyncReplication") {
  description = "Runs the Maven async-repl acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("async-repl"),
    excludeTags =
      arrayOf(
        "rdbms-aurora",
        "rdbms-aurora-mysql",
        "rdbms-oracle",
        "multi-db-test",
        "compatibility-test",
        "history",
      ),
    exclusions = arrayOf("**/*$*.class"),
    preferredExtension = null,
  )
}

tasks.register<Test>("itArchiverless") {
  description = "Runs the Maven archiverless acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("multi-db-test"),
    excludeTags = arrayOf("rdbms", "history", "archiverless-wip"),
    exclusions = physicalTenantIdentityPatterns + arrayOf("**/*$*.class"),
    systemProperties = mapOf("test.integration.camunda.archiverless.enabled" to "true"),
  )
}

tasks.register<Test>("itArchiverlessIdentity") {
  description = "Runs the Maven archiverless-identity acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = physicalTenantIdentityPatterns,
    includeTags = arrayOf("multi-db-test"),
    excludeTags = arrayOf("rdbms", "history"),
    exclusions = arrayOf("**/*$*.class"),
    systemProperties = mapOf("test.integration.camunda.archiverless.enabled" to "true"),
  )
}

tasks.register<Test>("itPhysicalTenant") {
  description = "Runs the Maven physical-tenant acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("multi-db-test"),
    excludeTags = arrayOf("rdbms", "history", "multi-db-physical-tenants"),
    exclusions =
      physicalTenantIdentityPatterns +
        arrayOf(
          "**/*$*.class",
          "**/mcp/authentication/BasicAuthMcpServerIT.class",
          "**/mcp/authentication/OidcMcpServerIT.class",
        ),
  )
}

tasks.register<Test>("itPhysicalTenantIdentity") {
  description = "Runs the Maven physical-tenant-identity acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = physicalTenantIdentityPatterns,
    includeTags = arrayOf("multi-db-test"),
    excludeTags = arrayOf("rdbms", "history", "multi-db-physical-tenants"),
    exclusions = arrayOf("**/*$*.class"),
  )
}

tasks.register<Test>("itPhysicalTenantHistory") {
  description = "Runs the Maven physical-tenant-history acceptance-test profile."
  configureAcceptanceProfile(
    includePatterns = allItPatterns,
    includeTags = arrayOf("history"),
    excludeTags = arrayOf("rdbms"),
  )
}
