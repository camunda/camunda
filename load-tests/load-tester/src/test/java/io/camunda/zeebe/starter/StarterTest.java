/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.starter;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.camunda.zeebe.client.api.command.DeployResourceCommandStep1;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class StarterTest {

  private static final String BUILT_IN_MODEL = "bpmn/one_task.bpmn";

  private final DeployResourceCommandStep1 command = mock(DeployResourceCommandStep1.class);

  @Test
  void shouldAddModelFromClasspath() {
    // when
    Starter.addResource(command, BUILT_IN_MODEL);

    // then
    verify(command).addResourceFromClasspath(BUILT_IN_MODEL);
    verify(command, never()).addResourceFile(anyString());
  }

  @Test
  void shouldAddModelFromFileIfNotOnClasspath(@TempDir final Path folder) throws Exception {
    // given
    final var model = Files.writeString(folder.resolve("my-process.bpmn"), "<bpmn/>").toString();

    // when
    Starter.addResource(command, model);

    // then
    verify(command).addResourceFile(model);
    verify(command, never()).addResourceFromClasspath(anyString());
  }
}
