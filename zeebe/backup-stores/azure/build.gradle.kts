import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-backup"))
  api(project(":zeebe-backup-store-common"))
  api(libs.com.azure.azure.storage.blob)
  api(libs.com.azure.azure.storage.blob.batch)
  api(libs.com.azure.azure.core)
  api(libs.com.azure.azure.storage.common)
  api(libs.com.azure.azure.identity)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jdk8)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(project(":camunda-cluster"))
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.jspecify.jspecify)
  testImplementation(project(":zeebe-backup-testkit"))
  testImplementation(projectArtifact(":zeebe-backup-testkit", ArtifactKind.TESTS))
  testImplementation(project(":zeebe-protocol"))
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
}

description = "Zeebe Backup Store for Azure"
