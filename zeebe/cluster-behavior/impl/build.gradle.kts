plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-cluster-behavior-api"))
  implementation(project(":zeebe-cluster-behavior-encoding"))
  implementation(project(":zeebe-util"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.jspecify.jspecify)

  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
}

description = "Zeebe Cluster Behavior Implementation"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.*") }
