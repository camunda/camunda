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
      "org.jspecify:jspecify",
      "com.fasterxml.jackson.core:jackson-annotations",
      "com.fasterxml.jackson.core:jackson-core",
      "com.fasterxml.jackson.core:jackson-databind",
      "com.fasterxml.jackson.datatype:jackson-datatype-jsr310",
    )
}

dependencies {
  api(libs.org.jspecify.jspecify)
  implementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
}

description = "Zeebe Backup Segment Codec"
