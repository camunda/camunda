plugins { id("buildlogic.docker-image-test-conventions") }

// Same mirror-first order as the monorepo settings, so test dependencies resolve from the local
// Gradle cache without network access.
repositories {
  maven("https://maven-central.storage-download.googleapis.com/maven2")
  mavenCentral()
}
