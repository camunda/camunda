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
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.org.apache.commons.commons.compress)
  implementation(libs.com.github.luben.zstd.jni)
  api(libs.software.amazon.awssdk.sdk.core)
  api(libs.software.amazon.awssdk.s3)
  api(libs.software.amazon.awssdk.regions)
  api(libs.software.amazon.awssdk.auth)
  api(libs.software.amazon.awssdk.aws.core)
  api(libs.software.amazon.awssdk.netty.nio.client)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jdk8)
  api(libs.software.amazon.awssdk.http.client.spi)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  api(libs.org.reactivestreams.reactive.streams)
  implementation(project(":zeebe-util"))
  implementation(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  testImplementation(project(":zeebe-backup-testkit"))
  testImplementation(projectArtifact(":zeebe-backup-testkit", ArtifactKind.TESTS))
  testImplementation(libs.org.apache.commons.commons.lang3)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.org.testcontainers.testcontainers.localstack)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.params)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(project(":zeebe-protocol"))
}

description = "Zeebe Backup Store for S3"
