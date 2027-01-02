plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.allowed-dependencies-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

mutationTesting { defaultTargetClasses = setOf("io.camunda.zeebe.log.records.*") }

allowedDependencies {
  allowed =
    setOf(
      "project::zeebe-log-format",
      "project::zeebe-protocol",
      "project::zeebe-protocol-impl",
      "project::zeebe-cluster-behavior-api",
      "project::zeebe-cluster-behavior-encoding",
      "project::zeebe-msgpack-codegen",
      "project::zeebe-msgpack-core",
      "project::zeebe-msgpack-value",
      "project::zeebe-util",
      "project::zeebe-auth",
      "project::camunda-cluster",
      "project::camunda-security-protocol",
      "io.camunda:camunda-security-library-api",
      "org.agrona:agrona",
      "org.jspecify:jspecify",
      "org.slf4j:slf4j-api",
      "net.jcip:jcip-annotations",
      "com.fasterxml.jackson.core:jackson-annotations",
      "com.fasterxml.jackson.core:jackson-core",
      "com.fasterxml.jackson.core:jackson-databind",
      "com.fasterxml.jackson.datatype:jackson-datatype-jsr310",
      "org.msgpack:jackson-dataformat-msgpack",
      "org.msgpack:msgpack-core",
      "io.github.resilience4j:resilience4j-core",
      "io.github.resilience4j:resilience4j-retry",
    )
}

dependencies {
  api(project(":zeebe-log-format"))
  api(project(":zeebe-protocol"))
  implementation(project(":zeebe-msgpack-core"))
  implementation(project(":zeebe-msgpack-value"))
  implementation(project(":zeebe-protocol-impl"))
  implementation(libs.org.agrona.agrona)
  api(libs.org.jspecify.jspecify)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

description = "Zeebe Log Records"
