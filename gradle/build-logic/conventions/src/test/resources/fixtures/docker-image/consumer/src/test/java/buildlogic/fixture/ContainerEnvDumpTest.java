package buildlogic.fixture;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Stands in for a real container test: it never starts a container, it only records the image
 * the build passed to the test JVM, so the TestKit test can assert the wiring.
 */
@Tag("container")
class ContainerEnvDumpTest {

  @Test
  void shouldDumpContainerImageEnvironment() throws Exception {
    final var imageEnvironment =
        String.join(
            "|",
            System.getenv("CAMUNDA_TEST_DOCKER_IMAGE"),
            System.getenv("CAMUNDA_CONTAINER_IMAGE"),
            System.getenv("CAMUNDA_CONTAINER_VERSION"));

    final var dump = Path.of("build", "fixture-env.txt");
    Files.createDirectories(dump.getParent());
    Files.writeString(dump, imageEnvironment);
  }
}
