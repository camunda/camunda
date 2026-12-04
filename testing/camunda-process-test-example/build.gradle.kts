plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
}

java { disableAutoTargetJvm() }
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

// Maven surefire excludes *Test classes; failsafe runs them as ITs (require Docker/Testcontainers).
tasks.named<Test>("test") { exclude("**/*Test.class", "**/*Test\$*.class") }

// All tests in this module require Docker/Testcontainers, including *Test classes.
tasks.named<Test>("it") {
  description = "Runs integration tests (require Docker)"
  setIncludes(setOf("**/*Test.class", "**/*Test\$*.class"))
}

dependencies {
  implementation(project(":camunda-spring-boot-starter"))
  testImplementation(project(":camunda-process-test-spring"))
  testImplementation(project(":camunda-process-test-java"))
  testImplementation(project(":camunda-process-test-json-test-cases"))
  testImplementation(libs.org.springframework.boot.spring.boot.starter.test)
  testImplementation(libs.org.springframework.boot.spring.boot.test)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(libs.org.wiremock.integrations.wiremock.spring.boot)
}

description = "Camunda Process Test Example"
