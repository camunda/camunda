plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.com.google.guava.guava)
  api(libs.software.amazon.awssdk.http.client.spi)
  api(libs.software.amazon.awssdk.regions)
  api(libs.software.amazon.awssdk.auth)
  api(libs.software.amazon.awssdk.aws.core)
  api(libs.software.amazon.awssdk.sdk.core)
  api(libs.software.amazon.awssdk.s3)
  api(libs.software.amazon.awssdk.apache.client)
  implementation(project(":zeebe-util"))
  implementation(project(":camunda-cluster"))
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.org.testcontainers.testcontainers.localstack)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.awaitility.awaitility)
}

description = "Dynamic NodeId Provider"
