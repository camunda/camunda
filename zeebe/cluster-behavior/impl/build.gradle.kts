plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-cluster-behavior-api"))
  implementation(project(":zeebe-cluster-behavior-encoding"))
  implementation(project(":zeebe-util"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.jspecify.jspecify)
}

description = "Zeebe Cluster Behavior Implementation"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.*") }
