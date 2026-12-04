plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.spring-configuration-metadata-conventions")
}

java { disableAutoTargetJvm() }
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":camunda-process-test-java"))
  implementation(project(":camunda-process-test-coverage"))
  annotationProcessor(libs.org.springframework.boot.spring.boot.configuration.processor)
  implementation(project(":camunda-process-test-json-test-cases"))
  implementation(project(":camunda-process-test-langchain4j"))
  implementation(project(":camunda-spring-boot-starter"))
  implementation(project(":camunda-client-java"))
  implementation(libs.org.springframework.spring.test)
  implementation(libs.org.springframework.spring.core)
  implementation(libs.org.springframework.spring.context)
  implementation(libs.org.springframework.spring.beans)
  implementation(libs.org.springframework.boot.spring.boot)
  implementation(libs.org.springframework.boot.spring.boot.test)
  implementation(libs.org.springframework.boot.spring.boot.autoconfigure)
  implementation(libs.com.google.code.findbugs.jsr305)
  implementation(libs.org.checkerframework.checker.qual)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.org.apache.httpcomponents.client5.httpclient5)
  implementation(libs.org.apache.httpcomponents.core5.httpcore5)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.io.grpc.grpc.api)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(project(":zeebe-bpmn-model"))
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.wiremock.integrations.wiremock.spring.boot)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  testImplementation(libs.tools.jackson.core.jackson.databind)
}

description = "Camunda Process Test Spring"
