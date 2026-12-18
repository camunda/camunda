plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-util"))
  api(project(":zeebe-protocol"))
  api(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

description = "Zeebe Cluster Behavior API"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.*") }
