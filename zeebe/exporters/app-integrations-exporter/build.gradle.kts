plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
}

dependencies {
  implementation(project(":zeebe-exporter-api"))
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  api(libs.org.apache.httpcomponents.httpclient)
  api(libs.org.apache.httpcomponents.httpcore)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  implementation(libs.dev.failsafe.failsafe)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.org.slf4j.slf4j.api)

  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(project(":zeebe-exporter-test"))
  testImplementation(project(":zeebe-protocol-test-util"))
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.wiremock.wiremock.standalone)
}

description = "Camunda App Integrations Exporter"
