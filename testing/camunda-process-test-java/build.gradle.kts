import buildlogic.filterMavenResources
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Jar

plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("com.gradleup.shadow")
}

abstract class GenerateGitPropertiesTask : DefaultTask() {
  @get:Input abstract val gitRef: Property<String>
  @get:OutputFile abstract val outputFile: RegularFileProperty

  @TaskAction
  fun generate() {
    outputFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText("git.branch=${gitRef.get()}\n")
    }
  }
}

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

val generateGitProperties =
  tasks.register<GenerateGitPropertiesTask>("generateGitProperties") {
    gitRef.set(
      providers
        .exec { commandLine("git", "rev-parse", "--abbrev-ref", "HEAD") }
        .standardOutput
        .asText
        .map(String::trim)
    )
    outputFile.set(layout.buildDirectory.file("generated/resources/git.properties"))
  }

tasks.named<ProcessResources>("processResources") {
  dependsOn(generateGitProperties)
  this.filterMavenResources(
    this,
    "processTestJavaResourceTokens",
    mapOf(
      "version.elasticsearch.container" to libs.versions.parent.elasticsearch.container.get(),
      "io.camunda.process.test.camundaDockerImageName" to "camunda/camunda",
      "io.camunda.process.test.camundaDockerImageVersion" to project.version.toString(),
      "io.camunda.process.test.connectorsDockerImageName" to "camunda/connectors-bundle",
      "io.camunda.process.test.connectorsDockerImageVersion" to
        libs.versions.camunda.process.test.connectors.docker.image.get(),
    ),
  )
  from(generateGitProperties.map { it.outputFile })
}

tasks.named<ShadowJar>("shadowJar") {
  archiveClassifier.set("")
  dependencies { include(dependency("org.awaitility:awaitility")) }
  relocate("org.awaitility", "io.camunda.shaded.awaitility") {}
}

tasks.named<Jar>("jar") { enabled = false }

// The disabled jar task leaves runtimeElements pointing at a jar that is never built. Expose the
// shadow jar instead so project dependents get the classes with the relocated awaitility.
configurations {
  named("runtimeElements") {
    outgoing.artifacts.clear()
    outgoing.artifact(tasks.named("shadowJar"))
  }
}

(publishing.publications["maven"] as MavenPublication).artifact(tasks.named("shadowJar"))

dependencies {
  implementation(project(":camunda-process-test-json-test-cases"))
  implementation(project(":camunda-process-test-coverage"))
  api(libs.org.testcontainers.testcontainers)
  api(libs.org.testcontainers.testcontainers.elasticsearch)
  implementation(libs.com.github.docker.java.docker.java.api)
  api(libs.org.junit.jupiter.junit.jupiter.api)
  api(libs.org.junit.platform.junit.platform.commons)
  api(libs.org.junit.jupiter.junit.jupiter.params)
  implementation(libs.org.slf4j.slf4j.api)
  api(project(":camunda-client-java"))
  api(libs.org.assertj.assertj.core)
  api(libs.org.awaitility.awaitility)
  api(libs.org.apache.httpcomponents.client5.httpclient5)
  api(libs.org.apache.httpcomponents.core5.httpcore5)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.org.apache.commons.commons.lang3)
  implementation(libs.commons.io.commons.io)
  implementation(libs.javax.annotation.javax.annotation.api)
  compileOnly(libs.org.immutables.value)
  annotationProcessor(libs.org.immutables.value)
  implementation(project(":zeebe-bpmn-model"))
  api(libs.org.camunda.bpm.model.camunda.dmn.model)
  api(libs.org.camunda.bpm.model.camunda.xml.model)
  testImplementation(libs.tools.jackson.core.jackson.core)
  testImplementation(libs.tools.jackson.core.jackson.databind)
  testImplementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jdk8)
  testImplementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.wiremock.wiremock.standalone)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
}

description = "Camunda Process Test Java"
