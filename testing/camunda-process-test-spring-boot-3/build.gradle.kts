import buildlogic.OptionalDependenciesPomAction

plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.spring-boot-3-conventions")
  id("com.gradleup.shadow")
}

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(17) }
tasks.named<JavaCompile>("compileTestJava") {
  exclude("io/camunda/process/test/api/Jackson3JsonMapperIT.java")
}

dependencies {
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":camunda-process-test-spring")) {
    exclude(group = "io.camunda", module = "camunda-spring-boot-starter")
  }
  implementation(project(":camunda-process-test-java"))
  implementation(project(":camunda-process-test-json-test-cases"))
  implementation(project(":camunda-spring-boot-3-starter"))
  implementation(project(":camunda-client-java"))

  testImplementation(project(":camunda-process-test-coverage"))
  testImplementation(project(":zeebe-bpmn-model"))
  testCompileOnly(project(":camunda-spring-boot-starter"))
  testImplementation(project(":camunda-process-test-langchain4j"))
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.wiremock.integrations.wiremock.spring.boot)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(libs.org.springframework.boot.spring.boot.test)
}

publishing {
  publications.named<MavenPublication>("maven") {
    pom.withXml(
      OptionalDependenciesPomAction(
        mapOf("io.camunda:camunda-process-test-spring" to project.version.toString())
      )
    )
  }
}

tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
  archiveClassifier.set("")
  dependsOn(
    ":camunda-process-test-java:shadowJar",
    ":camunda-spring-boot-3-starter:shadowJar",
  )
  dependencies { include(project(":camunda-process-test-spring")) }
  mergeServiceFiles()
}

tasks.named<Jar>("jar") { enabled = false }

(publishing.publications["maven"] as MavenPublication).artifact(tasks.named("shadowJar"))

sourceSets {
  test {
    java.srcDir("../camunda-process-test-spring/src/test/java")
    resources.srcDir("../camunda-process-test-spring/src/test/resources")
  }
}

description = "Camunda Process Test Spring Boot 3"
