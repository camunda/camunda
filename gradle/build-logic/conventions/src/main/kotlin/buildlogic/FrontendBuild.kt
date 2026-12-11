package buildlogic

import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.api.Project
import org.gradle.api.provider.Provider

/**
 * Whether the frontend builds are skipped. They are skipped by default because most local builds
 * and container tests only exercise the backend; pass `-Pskip.fe.build=false` to build them.
 */
fun Project.frontendBuildSkipped(): Provider<Boolean> =
  providers.gradleProperty("skip.fe.build").orElse("true").asEnabledFlag()
