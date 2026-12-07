import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  api(project(":zeebe-scheduler"))
  implementation(project(":zeebe-stream-platform"))
  implementation(project(":zeebe-msgpack-value"))
  implementation(project(":zeebe-db"))
  implementation(project(":zeebe-logstreams"))
  implementation(project(":zeebe-protocol-impl"))
  api(project(":zeebe-protocol"))
  implementation(project(":zeebe-snapshots"))
  implementation(project(":zeebe-backup-segment"))
  implementation(project(":zeebe-log-format"))
  implementation(project(":zeebe-journal"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.io.micrometer.micrometer.core)
  api(libs.io.micrometer.micrometer.commons)
  api(libs.io.opentelemetry.opentelemetry.api)
  implementation(libs.io.opentelemetry.opentelemetry.context)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jdk8)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  implementation(libs.com.cronutils.cron.utils)
  api(libs.org.agrona.agrona)
  implementation(project(":zeebe-transport"))
  implementation(project(":zeebe-broker-client"))
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(libs.net.jqwik.jqwik.api)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.io.opentelemetry.opentelemetry.sdk.testing)
  testImplementation("io.opentelemetry:opentelemetry-sdk-trace")
}

description = "Zeebe Backup"
