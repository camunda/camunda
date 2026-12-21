plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
}

dependencies {
  implementation(project(":configuration"))
  implementation(project(":camunda-search-client-connect"))
  implementation(project(":zeebe-util"))
  implementation(libs.co.elastic.clients.elasticsearch.java)
  implementation(libs.co.elastic.clients.elasticsearch.rest5.client)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.jakarta.json.jakarta.json.api)
  implementation(libs.org.springframework.boot.spring.boot)
  implementation(libs.org.springframework.spring.core)
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.info.picocli.picocli)
  implementation(libs.org.slf4j.slf4j.api)

  testImplementation(libs.org.junit.jupiter.junit.jupiter.api)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.params)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.apache.httpcomponents.core5.httpcore5)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.com.github.docker.java.docker.java.api)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.elasticsearch)
  testImplementation(libs.org.assertj.assertj.core)
  testImplementation(libs.org.mockito.mockito.core)
}

description = "ES9 Index Migrator"
