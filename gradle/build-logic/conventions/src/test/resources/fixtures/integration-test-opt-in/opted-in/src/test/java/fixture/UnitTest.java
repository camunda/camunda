/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package fixture;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class UnitTest {

  @Test
  void shouldRun() throws Exception {
    writeMarker("UnitTest");
  }

  static void writeMarker(String name) throws Exception {
    Path marker = Path.of("build", "ran", name + ".txt");
    Files.createDirectories(marker.getParent());
    Files.writeString(marker, "ran");
  }
}
