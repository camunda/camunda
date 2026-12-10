import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-backup"))
  api(project(":zeebe-backup-store-common"))
  implementation(project(":zeebe-protocol"))
  implementation(project(":camunda-cluster"))
  implementation(project(":zeebe-util"))
  implementation(libs.org.jspecify.jspecify)
  api(libs.com.google.cloud.google.cloud.core)
  api(libs.com.google.cloud.google.cloud.storage) {
    exclude(group = "org.codehaus.mojo", module = "animal-sniffer-annotations")
    exclude(group = "io.perfmark", module = "perfmark-api")
  }
  api(libs.com.google.api.gax)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jdk8)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.org.slf4j.slf4j.api)
  testImplementation(project(":zeebe-backup-testkit"))
  testImplementation(projectArtifact(":zeebe-backup-testkit", ArtifactKind.TESTS))
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.params)
  testImplementation(libs.org.apache.commons.commons.lang3)
  testImplementation(libs.com.github.docker.java.docker.java.api)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
  testImplementation(project(":zeebe-protocol"))
}

description = "Zeebe Backup Store for GCS"
