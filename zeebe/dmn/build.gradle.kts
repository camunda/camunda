plugins { id("buildlogic.server-conventions") }

dependencies {
  implementation(project(":zeebe-feel-integration"))
  implementation(project(":zeebe-util"))
  // Exclude transitive 7.24.0 coordinates from dmn-engine so we use the forked reactor modules
  // (:camunda-dmn-model and :camunda-xml-model) consistently with parent/pom.xml.
  api(libs.org.camunda.bpm.extension.dmn.scala.dmn.engine) {
    exclude(group = "org.camunda.bpm.model")
  }
  api(libs.org.scala.lang.scala.library)
  api(project(":camunda-dmn-model"))
  implementation(project(":camunda-xml-model"))
  api(libs.org.agrona.agrona)
  api(libs.org.camunda.feel.feel.engine)
  implementation(project(":zeebe-msgpack-core"))
  implementation(libs.org.jspecify.jspecify)
  testImplementation(project(":zeebe-test-util"))
}

description = "Zeebe DMN Engine"
