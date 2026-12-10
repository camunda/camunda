plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.allowed-dependencies-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

mutationTesting { defaultTargetClasses = setOf("io.camunda.zeebe.backup.segment.*") }

allowedDependencies {
  allowed =
    setOf(
      "project::zeebe-log-format",
      "org.agrona:agrona",
      "org.jspecify:jspecify",
      "com.github.luben:zstd-jni",
      "com.fasterxml.jackson.core:jackson-annotations",
      "com.fasterxml.jackson.core:jackson-core",
      "com.fasterxml.jackson.core:jackson-databind",
      "com.fasterxml.jackson.datatype:jackson-datatype-jsr310",
    )
}

dependencies {
  api(project(":zeebe-log-format"))
  api(libs.org.agrona.agrona)
  api(libs.org.jspecify.jspecify)
  implementation(libs.com.github.luben.zstd.jni)
  implementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  testImplementation(project(":zeebe-log-records"))
  testImplementation(project(":zeebe-protocol"))
  testImplementation(project(":zeebe-protocol-impl"))
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

description = "Zeebe Backup Segment Codec"
