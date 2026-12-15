plugins { id("buildlogic.server-conventions") }

dependencies {
  implementation(project(":zeebe-exporter-api"))
  implementation(project(":zeebe-exporter-common"))
  implementation(project(":camunda-db-rdbms"))
  implementation(project(":camunda-search-domain"))
  implementation(project(":zeebe-protocol"))
  implementation(libs.io.camunda.security.library.api)
  implementation(libs.io.camunda.security.library.core)
  implementation(libs.org.agrona.agrona)
  implementation(project(":camunda-security-protocol"))
  implementation(project(":zeebe-broker"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.org.apache.commons.commons.lang3)
  api(libs.com.github.ben.manes.caffeine.caffeine)
  implementation(libs.org.jetbrains.annotations)
  api(libs.io.micrometer.micrometer.core)
  testImplementation(project(":zeebe-protocol-test-util"))
  testImplementation(project(":zeebe-auth"))
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.awaitility.awaitility)
}

description = "RDBMS Exporter"
