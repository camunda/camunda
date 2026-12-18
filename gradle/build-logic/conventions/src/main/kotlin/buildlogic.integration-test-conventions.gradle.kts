import buildlogic.VerifyIntegrationTestOptIn
import org.gradle.kotlin.dsl.named

plugins { id("buildlogic.java-conventions") }

// This module owns an `it` task, so the opt-in guard registered by java-conventions does not apply.
tasks.named<VerifyIntegrationTestOptIn>("verifyIntegrationTestOptIn") { enabled = false }

val itPatterns = listOf("**/IT*.class", "**/*IT.class", "**/*ITCase.class")

tasks.named<Test>("test") { exclude(itPatterns) }

val it =
  tasks.register<Test>("it") {
    group = "verification"
    description = "Runs integration tests (Maven Failsafe equivalent)"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.named("test"))
    include(itPatterns)
    providers.gradleProperty("it.exclude.tests").orNull?.split(",")?.forEach {
      filter.excludeTestsMatching(it.trim())
    }
  }

tasks.named("check") { dependsOn(it) }
