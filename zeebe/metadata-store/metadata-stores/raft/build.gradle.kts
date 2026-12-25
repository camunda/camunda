import buildlogic.ArtifactKind
import buildlogic.projectArtifact

plugins { id("buildlogic.server-conventions") }

dependencies {
  api(project(":zeebe-metadata-store-api"))
  api(project(":zeebe-metadata-store-impl"))
  api(project(":zeebe-atomix-cluster"))
  api(project(":camunda-cluster"))
  implementation(project(":zeebe-atomix-messaging-api"))
  api(project(":zeebe-scheduler"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-msgpack-value"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.org.slf4j.slf4j.api)

  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(project(":zeebe-metadata-store-in-memory"))
}

description = "Zeebe Cluster Metadata Store Raft"
