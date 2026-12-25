import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.compile.JavaCompile

val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

// Runs Spring's configuration processor, like the annotationProcessorPaths entry in the Maven
// modules, and makes compileJava run after processResources so the processor sees
// META-INF/additional-spring-configuration-metadata.json. Maven does this through its lifecycle:
// https://docs.spring.io/spring-boot/specification/configuration-metadata/annotation-processor.html
plugins.withType<JavaPlugin> {
  dependencies {
    add(
      "annotationProcessor",
      versionCatalog
        .findLibrary("org-springframework-boot-spring-boot-configuration-processor")
        .get(),
    )
  }

  tasks.named<JavaCompile>("compileJava") {
    inputs
      .files(tasks.named("processResources"))
      .withPathSensitivity(PathSensitivity.RELATIVE)
      .withPropertyName("additionalSpringConfigurationMetadata")
  }
}
