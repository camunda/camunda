plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-cluster-behavior-api"))
  api(project(":zeebe-msgpack-value"))
  api(project(":zeebe-protocol"))
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(project(":zeebe-util"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.jspecify.jspecify)
}

description = "Zeebe Cluster Behavior Encoding"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.*") }
