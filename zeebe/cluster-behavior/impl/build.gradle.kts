plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-cluster-behavior-api"))
  implementation(libs.org.jspecify.jspecify)

  testImplementation(project(":zeebe-util"))
}

description = "Zeebe Cluster Behavior Implementation"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.tracker.stub.*") }
