plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
}

dependencies {
  implementation(libs.io.camunda.security.library.spring.boot.starter)
  implementation(libs.io.camunda.security.library.api)
  implementation(project(":camunda-security-core"))
  implementation(project(":zeebe-gateway-rest"))
  implementation(project(":webapps-common"))
  implementation(project(":camunda-spring-utils"))
  implementation(libs.org.springframework.boot.spring.boot.starter.thymeleaf)
  implementation(libs.org.thymeleaf.thymeleaf)
  runtimeOnly(project(":webapp-webjar"))

  api(libs.jakarta.annotation.jakarta.annotation.api)
  api(libs.jakarta.servlet.jakarta.servlet.api)
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.org.springframework.spring.core)
  api(libs.org.springframework.spring.beans)
  api(libs.org.springframework.spring.context)
  api(libs.org.springframework.spring.web)
  api(libs.org.springframework.spring.webmvc)
  api(libs.org.springframework.security.spring.security.core)

  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.springframework.boot.spring.boot.starter.test)
  testImplementation(libs.org.springframework.boot.spring.boot.starter.web)
  testImplementation(libs.org.springframework.boot.spring.boot)
  testImplementation(libs.org.springframework.boot.spring.boot.autoconfigure)
  testImplementation(libs.org.springframework.boot.spring.boot.test)
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(libs.org.springframework.boot.spring.boot.resttestclient)
  testImplementation(libs.org.springframework.boot.spring.boot.restclient)
}

description = "Webapp Server"
