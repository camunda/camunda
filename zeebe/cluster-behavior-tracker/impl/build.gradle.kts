plugins { id("buildlogic.server-conventions") }

dependencies {
  api(project(":zeebe-cluster-behavior-tracker-api"))
  api(project(":zeebe-cluster-behavior"))
  implementation(libs.org.jspecify.jspecify)

  testImplementation(project(":zeebe-util"))
}

description = "Zeebe Cluster Behavior Tracker Implementation"
