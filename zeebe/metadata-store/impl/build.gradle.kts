plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-metadata-store-api"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-msgpack-core"))
  implementation(project(":zeebe-msgpack-value"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.org.slf4j.slf4j.api)

  testImplementation(libs.org.junit.jupiter.junit.jupiter.params)
  testImplementation(libs.org.awaitility.awaitility)
}

description = "Zeebe Cluster Metadata Store Implementation"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.metadata.store.impl.*") }
