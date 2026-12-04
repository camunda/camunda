plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  alias(libs.plugins.spring.boot)
}

dependencies {
  implementation(project(":zeebe-protocol"))
  implementation(libs.com.google.guava.guava)
  implementation(libs.io.grpc.grpc.api)
  implementation(project(":camunda-client-java"))
  implementation(project(":camunda-spring-boot-starter"))
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.org.springframework.boot.spring.boot.health)
  implementation(libs.org.springframework.boot.spring.boot.starter.webflux)
  implementation(libs.org.springframework.spring.webflux)
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(libs.org.springframework.boot.spring.boot)
  implementation(libs.org.springframework.boot.spring.boot.autoconfigure)
  implementation(libs.org.springframework.boot.spring.boot.starter.actuator)
  implementation(libs.org.springframework.spring.context)
  implementation(libs.org.springframework.spring.beans)
  implementation(libs.jakarta.annotation.jakarta.annotation.api)
  implementation(libs.org.apache.commons.commons.lang3)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.apache.logging.log4j.log4j.api)
  implementation(libs.org.apache.logging.log4j.log4j.core)
  implementation(libs.org.apache.logging.log4j.log4j.slf4j2.impl)
  implementation(libs.org.apache.logging.log4j.log4j.layout.template.json)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.io.micrometer.micrometer.commons)
  implementation(libs.io.micrometer.micrometer.registry.prometheus)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  testImplementation(libs.org.springframework.boot.spring.boot.starter.test)
  testImplementation(libs.org.springframework.boot.spring.boot.test)
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(project(":camunda-process-test-java"))
}

springBoot { mainClass.set("io.camunda.zeebe.LoadTesterApplication") }

description = "Camunda Load Tester"
