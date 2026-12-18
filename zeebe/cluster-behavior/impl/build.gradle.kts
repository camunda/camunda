import buildlogic.ArtifactKind
import buildlogic.projectArtifact

plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  api(project(":zeebe-cluster-behavior-api"))
  api(project(":zeebe-cluster-gossip-api"))
  // GossipClusterMembers takes the ClusterMembershipService of the cluster
  api(project(":zeebe-atomix-membership-api"))
  // LocalViewTracker extends Actor, so the broker that submits it needs the scheduler to compile
  api(project(":zeebe-scheduler"))
  implementation(project(":camunda-cluster"))
  implementation(project(":zeebe-atomix-utils"))
  implementation(project(":zeebe-cluster-behavior-encoding"))
  implementation(project(":zeebe-msgpack-core"))
  implementation(project(":zeebe-util"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.jspecify.jspecify)

  testImplementation(project(":zeebe-test-util"))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(project(":zeebe-cluster-gossip-testkit"))
  testImplementation(project(":zeebe-cluster-gossip-swim"))
  testImplementation(project(":zeebe-atomix-cluster"))
  testImplementation(libs.io.micrometer.micrometer.core)
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.awaitility.awaitility)
}

description = "Zeebe Cluster Behavior Implementation"

mutationTesting { defaultTargetClasses.add("io.camunda.zeebe.clusterbehavior.*") }
