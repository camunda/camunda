import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  implementation(project(":camunda-cluster"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(project(":zeebe-scheduler"))
  api(libs.io.opentelemetry.opentelemetry.api)
  implementation(libs.io.opentelemetry.opentelemetry.context)
  testImplementation(libs.io.opentelemetry.opentelemetry.sdk.testing)
  testImplementation("io.opentelemetry:opentelemetry-sdk-trace")
  api(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-db"))
  implementation(project(":zeebe-protocol-impl"))
  implementation(project(":zeebe-log-format"))
  implementation(project(":zeebe-log-records"))
  implementation(project(":zeebe-logstreams"))
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(project(":zeebe-msgpack-value"))
  implementation(project(":zeebe-msgpack-codegen"))
  annotationProcessor(project(":zeebe-msgpack-codegen"))
  api(libs.io.micrometer.micrometer.core)
  api(libs.io.micrometer.micrometer.commons)
  testImplementation(project(":zeebe-bpmn-model"))
  testImplementation(project(":zeebe-msgpack-core"))
  testImplementation(libs.junit.junit)
  testImplementation(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.apache.logging.log4j.log4j.core)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.junit.platform.junit.platform.commons)
  testImplementation(projectArtifact(":zeebe-logstreams", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
}

description = "Zeebe Stream Platform"
