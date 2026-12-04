plugins { id("buildlogic.java-conventions") }

val itPatterns = listOf("**/IT*.class", "**/*IT.class", "**/*ITCase.class")

tasks.named<Test>("test") { exclude(itPatterns) }

val it =
  tasks.register<Test>("it") {
    group = "verification"
    description = "Runs integration tests (Maven Failsafe equivalent)"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.named("test"))
    include(itPatterns)
    providers.gradleProperty("it.exclude.tests").orNull?.split(",")?.forEach {
      filter.excludeTestsMatching(it.trim())
    }
  }

tasks.named("check") { dependsOn(it) }
