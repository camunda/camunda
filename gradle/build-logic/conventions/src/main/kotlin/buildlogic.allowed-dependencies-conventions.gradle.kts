/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
/*
 * Convention plugin that enforces a compile/runtime dependency allowlist on a module,
 * mirroring Maven's enforcer bannedDependencies allowlist in Gradle.
 */

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

interface AllowedDependenciesExtension {
  /** Allowed artifacts as `"group:module"` or `"project::project-name"`. */
  val allowed: SetProperty<String>
}

abstract class CheckAllowedDependenciesTask : DefaultTask() {
  @get:Input abstract val modulePath: Property<String>

  @get:Input abstract val configurationName: Property<String>

  @get:Input abstract val allowedDependencies: SetProperty<String>

  @get:Input abstract val resolvedDependencies: SetProperty<String>

  @TaskAction
  fun verify() {
    val allowedSet = allowedDependencies.get()
    val unexpected = resolvedDependencies.get() - allowedSet
    if (unexpected.isNotEmpty()) {
      throw GradleException(
        "${modulePath.get()} ${configurationName.get()} contains disallowed dependencies: " +
          "${unexpected.sorted()}. Allowed: ${allowedSet.sorted()}."
      )
    }
  }
}

val allowedDeps = extensions.create<AllowedDependenciesExtension>("allowedDependencies")
val currentProjectPath = project.path

listOf("compileClasspath", "runtimeClasspath").forEach { configName ->
  val checkTask =
    tasks.register<CheckAllowedDependenciesTask>(
      "check${configName.replaceFirstChar(Char::uppercase)}Dependencies"
    ) {
      group = "verification"
      description = "Verifies $configName stays within the declared dependency allowlist."
      modulePath.set(currentProjectPath)
      configurationName.set(configName)
      allowedDependencies.set(allowedDeps.allowed)
      resolvedDependencies.set(
        configurations.named(configName).flatMap { cfg ->
          cfg.incoming.artifactView {}.artifacts.resolvedArtifacts.map { artifacts ->
            artifacts
              .map { artifact ->
                when (val id = artifact.id.componentIdentifier) {
                  is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                  is ProjectComponentIdentifier -> "project:${id.projectPath}"
                  else -> id.displayName
                }
              }
              .toSet()
          }
        }
      )
    }
  tasks.named("check") { dependsOn(checkTask) }
  // the Gradle CI gate only runs testClasses, so the allowlist must be part of it too
  tasks.named("testClasses") { dependsOn(checkTask) }
}
