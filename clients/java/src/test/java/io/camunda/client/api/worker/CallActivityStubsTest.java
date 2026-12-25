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
package io.camunda.client.api.worker;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.Protocol;
import org.junit.jupiter.api.Test;

final class CallActivityStubsTest {

  @Test
  void shouldMatchTheJobTypeTheEngineCreates() {
    // given
    final String processDefinitionId = "child-a";

    // when
    final String jobType = CallActivityStubs.jobType(processDefinitionId);

    // then
    assertThat(jobType).isEqualTo(Protocol.callActivityStubJobType(processDefinitionId));
  }
}
