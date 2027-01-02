import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.netty-tcnative-runtime-conventions")
  id("buildlogic.test-jar-conventions")
}

dependencies {
  implementation(project(":camunda-cluster"))
  testImplementation(libs.org.jspecify.jspecify)
  implementation(project(":zeebe-auth"))
  implementation(project(":zeebe-gateway-protocol-impl"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(libs.com.github.ben.manes.caffeine.caffeine)
  implementation(project(":zeebe-atomix-utils"))
  implementation(project(":zeebe-scheduler"))
  implementation(libs.io.opentelemetry.opentelemetry.api)
  implementation(libs.io.opentelemetry.opentelemetry.context)
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-protocol-impl"))
  implementation(project(":camunda-security-protocol"))
  implementation(libs.io.camunda.security.library.api)
  implementation(libs.io.camunda.security.library.core)
  implementation(project(":zeebe-msgpack-value"))
  implementation(project(":zeebe-msgpack-codegen"))
  implementation(project(":zeebe-broker-client"))
  implementation(project(":zeebe-cluster-config-api"))
  implementation(project(":camunda-search-domain"))
  api(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(project(":zeebe-atomix-messaging-api"))
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.org.springframework.spring.core)
  api(libs.io.micrometer.micrometer.commons)
  api(libs.io.micrometer.micrometer.core)
  runtimeOnly(libs.io.netty.netty.tcnative.boringssl.static)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(libs.junit.junit)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.mockito.mockito.core)
}

description = "Zeebe Gateway"
