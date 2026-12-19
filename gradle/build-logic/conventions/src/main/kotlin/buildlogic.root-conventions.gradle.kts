/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
/*
 * Root build conventions for repo-wide formatting.
 */

import buildlogic.skipWhen
import com.diffplug.gradle.spotless.SpotlessExtension
import io.camunda.gradle.flags.asEnabledFlag
import io.camunda.gradle.pom.PomResolver
import io.camunda.gradle.pom.resolvePomProperty

plugins {
  base
  id("com.diffplug.spotless")
}

val isCi =
  providers.environmentVariable("CI").map { it.equals("true", ignoreCase = true) }.getOrElse(false)
val quickly = providers.gradleProperty("quickly").asEnabledFlag()

// Single source of truth shared with the Maven spotless config.
val ktfmtVersion =
  resolvePomProperty(
    "plugin.version.ktfmt",
    PomResolver(providers.fileContents(layout.settingsDirectory.file("parent/pom.xml")).asText.get())
      .properties(),
  )

extensions.configure<SpotlessExtension> {
  isEnforceCheck = isCi

  // Markdown and kotlin mirror the spotless config of the root pom.xml, entry for entry and in the
  // same order; the pom step mirrors what Maven does per module. Excludes go on the file tree
  // rather than on targetExclude, which only filters after the walk.
  flexmark {
    target(
      fileTree(projectDir) {
        include("**/*.md")
        exclude(
          "**/target/**",
          "**/node_modules/**",
          "**/build/**",
          "**/.gradle/**",
          ".claude/worktrees/**",
          "optimize/client/**",
          "webapp/client/**",
          ".github/instructions/**",
          ".claude/agents/**",
          ".claude/rules/**",
          ".claude/skills/**",
          ".agents/skills/**",
          ".github/agents/**",
          ".github/workflows/**",
          "load-tests/skills/**",
          "docs/monorepo-docs/**",
          // The risk files start with a YAML front matter that agents read, see
          // docs/zeebe/risks/README.md; flexmark would reformat the markdown around it. Mirrors the
          // exclude in the root pom.xml.
          "docs/zeebe/risks/**",
        )
      }
    )
    flexmark()
  }

  kotlin {
    target(
      fileTree(projectDir) {
        include("**/*.kt")
        exclude("**/target/**", "**/node_modules/**", "**/build/**")
      }
    )
    ktfmt(ktfmtVersion).googleStyle()
  }

  pom {
    target(
      fileTree(projectDir) {
        include("**/pom.xml")
        exclude("**/build/**", "**/node_modules/**", "**/target/**")
      }
    )
    targetExclude(
      "webapp/client/pom.xml",
      "identity/client/pom.xml",
      "optimize/client/pom.xml",
    )
    sortPom()
  }
}

tasks.withType<com.diffplug.gradle.spotless.SpotlessTask>().configureEach {
  skipWhen(quickly)
}
