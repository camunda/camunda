package buildlogic

import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions

/**
 * Skips the task when [flag] is true. Reads the flag at execution time and, unlike an inline
 * `onlyIf` in a build script, does not capture the script object, which the configuration cache
 * cannot serialize.
 */
fun Task.skipWhen(flag: Provider<Boolean>) {
  onlyIf { !flag.get() }
}

/**
 * The task's JUnit Platform tag and filter options. Mutate these instead of calling
 * `useJUnitPlatform` again on an already-configured task: `useJUnitPlatform` replaces the framework
 * together with its options instance, silently dropping tags configured by other plugins. Reading
 * `options` works because java-conventions has already selected the JUnit Platform framework by the
 * time test tasks are configured.
 */
val Test.junitPlatformOptions: JUnitPlatformOptions
  get() = options as JUnitPlatformOptions
