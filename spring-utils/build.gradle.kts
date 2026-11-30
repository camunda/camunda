plugins { id("buildlogic.server-conventions") }

dependencies {
  api(project(":camunda-cluster"))
  api(libs.org.springframework.spring.context)
  api(libs.org.springframework.spring.core)
  api(libs.org.slf4j.slf4j.api)
  compileOnly(libs.org.springframework.boot.spring.boot)
  compileOnly(libs.io.camunda.security.library.api)
  compileOnly(libs.org.springframework.spring.web)
  compileOnly(libs.org.springframework.spring.webmvc)
  compileOnly(libs.jakarta.servlet.jakarta.servlet.api)
  testImplementation(libs.io.camunda.security.library.api)
  testImplementation(libs.org.springframework.spring.web)
  testImplementation(libs.org.springframework.spring.webmvc)
  testImplementation(libs.jakarta.servlet.jakarta.servlet.api)
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(libs.org.springframework.boot.spring.boot)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.api)
  testImplementation(libs.org.assertj.assertj.core)
}

description = "Camunda Spring Utils"
