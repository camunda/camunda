plugins { id("buildlogic.server-conventions") }

dependencies {
  api(project(":zeebe-cluster-behavior"))
  implementation(libs.org.jspecify.jspecify)
}

description = "Zeebe Cluster Behavior Tracker API"
