/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
/*
 * Convention plugin for opt-in JaCoCo code coverage.
 *
 * Disabled unless -Pjacoco is passed, so a regular build keeps the same test task inputs and build
 * cache keys.
 *
 * With -Pjacoco, `test` writes build/jacoco/test.exec and `jacocoTestReport` (run as a finalizer of
 * `test`) turns it into XML and HTML under build/reports/jacoco/test/. Integration tests are left
 * uninstrumented: `it` exercises most of the codebase without isolating what a change covers, and
 * it is the slowest suite in the build.
 * Modules under qa/ and zeebe/qa/ are skipped: their classes are integration harnesses and test
 * scaffolding, and most of them have no main source set at all.
 * No coverage thresholds.
 */

import buildlogic.requiredVersion
import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

val jacocoEnabled = providers.gradleProperty("jacoco").asEnabledFlag().getOrElse(false)
val relativeDir =
  layout.settingsDirectory.asFile
    .toPath()
    .relativize(layout.projectDirectory.asFile.toPath())
    .toString()
    .replace('\\', '/')
val isQaModule = relativeDir.startsWith("qa/") || relativeDir.startsWith("zeebe/qa/")

if (jacocoEnabled && !isQaModule) {
  pluginManager.apply("jacoco")
  pluginManager.withPlugin("java") {
    val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
    extensions.configure<JacocoPluginExtension> {
      toolVersion = versionCatalog.requiredVersion("jacoco")
    }

    val coveredTasks = setOf("test")

    // The exec path is set explicitly rather than left to the plugin's default, and missing .exec
    // files are skipped at execution time (also across configuration cache reuse).
    val report =
      tasks.named<JacocoReport>("jacocoTestReport") {
        description = "Generates the JaCoCo coverage report from the test task"
        executionData.setFrom(coveredTasks.map { layout.buildDirectory.file("jacoco/$it.exec") })
        mustRunAfter(tasks.matching { it.name in coveredTasks })
        reports {
          xml.required = true
          html.required = true
        }
      }

    tasks.withType<Test>().configureEach {
      // Other Test tasks (e.g. Optimize-specific ones) are not covered; the plugin enables all.
      val covered = name in coveredTasks
      extensions.configure<JacocoTaskExtension> { isEnabled = covered }
      if (covered) finalizedBy(report)
    }
  }
}
