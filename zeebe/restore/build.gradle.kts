import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  implementation(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":zeebe-backup"))
  implementation(project(":zeebe-backup-segment"))
  implementation(project(":zeebe-atomix-cluster"))
  implementation(project(":zeebe-db"))
  implementation(project(":zeebe-snapshots"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-journal"))
  implementation(project(":zeebe-log-format"))
  implementation(project(":zeebe-cluster-config-api"))
  implementation(project(":zeebe-scheduler"))
  implementation(project(":camunda-db-rdbms"))
  implementation(project(":zeebe-protocol"))
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.agrona.agrona)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  testImplementation(project(":zeebe-logstreams"))
  testImplementation(projectArtifact(":zeebe-logstreams", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-backup", ArtifactKind.TESTS))
  testImplementation(libs.io.opentelemetry.opentelemetry.api)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.params)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

description = "Zeebe Backup Restore"
