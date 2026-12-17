plugins {
  id("buildlogic.server-conventions")
  id("com.gradleup.shadow")
}

dependencies {
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-msgpack-value"))
  implementation(project(":zeebe-msgpack-core"))
  implementation(project(":zeebe-msgpack-codegen"))
  implementation(project(":zeebe-bpmn-model"))
  implementation(project(":zeebe-expression-language"))
  implementation(project(":zeebe-workflow-engine"))
  implementation(project(":zeebe-workflow-engine-api"))
  implementation(project(":zeebe-db"))
  implementation(project(":zeebe-stream-platform"))
  implementation(project(":zeebe-scheduler"))
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-protocol-impl"))
  implementation(project(":camunda-search-domain"))
  implementation(project(":camunda-security-core"))
  implementation(libs.io.camunda.security.library.api)
  implementation(libs.io.camunda.security.library.core)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.org.camunda.feel.feel.engine)
  implementation(libs.com.github.ben.manes.caffeine.caffeine)
  implementation(libs.org.openjdk.jmh.jmh.core)
  // jmh-generator-annprocess is `provided` in Maven (declared dep) AND configured as
  // annotation processor; mirror both so generated BenchmarkList / BenchmarkProfile classes exist.
  compileOnly(libs.org.openjdk.jmh.jmh.generator.annprocess)
  annotationProcessor(libs.org.openjdk.jmh.jmh.generator.annprocess)
  // generates the codecs of the @MsgpackObject benchmark values
  annotationProcessor(project(":zeebe-msgpack-codegen"))
}

// Mirrors maven-shade-plugin: produces a `benchmarks.jar` uberjar with org.openjdk.jmh.Main
// as Main-Class and merged service files; signed jar metadata is stripped.
// Not cacheable: the uberjar is ~136 MB and takes ~25s to rebuild, so a cache entry costs more
// than it saves (same reasoning as the distribution archives in :camunda-zeebe).
tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
  outputs.cacheIf { false }
  archiveBaseName.set("benchmarks")
  archiveClassifier.set("")
  archiveVersion.set("")
  manifest { attributes("Main-Class" to "org.openjdk.jmh.Main") }
  mergeServiceFiles()
  exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

description = "Camunda Microbenchmarks"
