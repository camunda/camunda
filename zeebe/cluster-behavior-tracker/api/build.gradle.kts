plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-cluster-behavior-api"))
  implementation(libs.org.jspecify.jspecify)
}

description = "Zeebe Cluster Behavior Tracker API"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.tracker.api.*") }
