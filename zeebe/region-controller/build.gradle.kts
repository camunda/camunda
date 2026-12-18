import buildlogic.projectArtifact
import buildlogic.ArtifactKind

plugins { id("buildlogic.server-conventions") }

dependencies {
  implementation(project(":zeebe-scheduler"))
  implementation(project(":zeebe-atomix-cluster"))
  implementation(project(":zeebe-atomix-membership-api"))
  implementation(project(":camunda-cluster"))
  implementation(project(":zeebe-cluster-config-api"))
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.jspecify.jspecify)

  testImplementation(libs.org.junit.jupiter.junit.jupiter.api)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.params)
  testRuntimeOnly(libs.org.junit.jupiter.junit.jupiter.engine)
  testImplementation(libs.org.assertj.assertj.core)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
}

description = "Zeebe Region Controller"
