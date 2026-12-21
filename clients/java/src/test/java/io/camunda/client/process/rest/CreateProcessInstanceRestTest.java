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
package io.camunda.client.process.rest;

import static io.camunda.client.api.command.CreateProcessInstanceCommandStep1.LATEST_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import com.github.tomakehurst.wiremock.client.WireMock;
import io.camunda.client.api.command.CommandWithTenantStep;
import io.camunda.client.api.command.CreateProcessInstanceCommandStep1;
import io.camunda.client.api.command.FinalCommandStep;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.client.protocol.rest.ProblemDetail;
import io.camunda.client.protocol.rest.ProcessInstanceCreationInstruction;
import io.camunda.client.protocol.rest.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.client.protocol.rest.ProcessInstanceCreationStartInstruction;
import io.camunda.client.protocol.rest.ProcessInstanceCreationStubCallActivitiesInstruction;
import io.camunda.client.protocol.rest.ProcessInstanceCreationTerminateInstruction;
import io.camunda.client.protocol.rest.ProcessInstanceResult;
import io.camunda.client.util.ClientRestTest;
import io.camunda.client.util.JsonUtil;
import io.camunda.client.util.RestGatewayPaths;
import io.camunda.client.util.RestGatewayService;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.assertj.core.api.Assertions;
import org.instancio.Instancio;
import org.junit.jupiter.api.Test;

public class CreateProcessInstanceRestTest extends ClientRestTest {

  public static final String ELEMENT_ID_A = "elementId_A";
  public static final String ELEMENT_ID_B = "elementId_B";

  private static final ProcessInstanceResult DUMMY_RESPONSE =
      Instancio.create(ProcessInstanceResult.class)
          .processInstanceKey("1")
          .parentProcessInstanceKey("2")
          .parentElementInstanceKey("3")
          .processDefinitionKey("4");

  @Test
  public void shouldCreateProcessInstanceByProcessInstanceKey() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    final ProcessInstanceEvent response =
        client.newCreateInstanceCommand().processDefinitionKey(123).send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getProcessDefinitionKey()).isEqualTo("123");
  }

  @Test
  public void shouldSetOperationReference() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);
    final long operationReference = 456;

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .operationReference(operationReference)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getOperationReference()).isEqualTo(operationReference);
  }

  @Test
  public void shouldCreateProcessInstanceByBpmnProcessId() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client.newCreateInstanceCommand().bpmnProcessId("testProcess").latestVersion().send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getProcessDefinitionId()).isEqualTo("testProcess");
    assertThat(request.getProcessDefinitionVersion()).isEqualTo(LATEST_VERSION);
  }

  @Test
  public void shouldCreateProcessInstanceByBpmnProcessIdAndVersion() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client.newCreateInstanceCommand().bpmnProcessId("testProcess").version(123).send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getProcessDefinitionId()).isEqualTo("testProcess");
    assertThat(request.getProcessDefinitionVersion()).isEqualTo(123);
  }

  @Test
  public void shouldCreateProcessInstanceWithStringVariables() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .variables("{\"foo\": \"bar\"}")
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getVariables()).containsOnly(entry("foo", "bar"));
  }

  @Test
  public void shouldCreateProcessInstanceWithInputStreamVariables() {
    // given
    final String variables = "{\"foo\": \"bar\"}";
    final InputStream inputStream =
        new ByteArrayInputStream(variables.getBytes(StandardCharsets.UTF_8));
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .variables(inputStream)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getVariables()).containsOnly(entry("foo", "bar"));
  }

  @Test
  public void shouldCreateProcessInstanceWithSingleVariable() {
    // given
    final String key = "key";
    final String value = "value";
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client.newCreateInstanceCommand().processDefinitionKey(123).variable(key, value).send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getVariables()).containsOnly(entry(key, value));
  }

  @Test
  public void shouldCreateProcessInstanceWithMapVariables() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .variables(Collections.singletonMap("foo", "bar"))
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getVariables()).containsOnly(entry("foo", "bar"));
  }

  @Test
  public void shouldCreateProcessInstanceWithObjectVariables() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .variables(new CreateProcessInstanceRestTest.VariableDocument())
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getVariables()).containsOnly(entry("foo", "bar"));
  }

  @Test
  void shouldAddVariablesIncrementally() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .addVariable("first", 1)
        .addVariable("second", 2)
        .addVariables(Collections.singletonMap("third", 3))
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getVariables())
        .containsOnly(entry("first", 1), entry("second", 2), entry("third", 3));
  }

  @Test
  public void shouldRaiseAnErrorIfRequestFails() {
    // given
    gatewayService.errorOnRequest(
        RestGatewayPaths.getProcessInstancesUrl(),
        () -> new ProblemDetail().title("Invalid request").status(400));

    // when
    assertThatThrownBy(
            () -> client.newCreateInstanceCommand().processDefinitionKey(123).send().join())
        .isInstanceOf(ProblemException.class)
        .hasMessageContaining("Invalid request");
  }

  @Test
  public void shouldAddStartInstruction() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .startBeforeElement(ELEMENT_ID_A)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    final List<ProcessInstanceCreationStartInstruction> startInstructionList =
        request.getStartInstructions();
    assertThat(startInstructionList).hasSize(1);
    final ProcessInstanceCreationStartInstruction startInstructionA = startInstructionList.get(0);
    assertThat(startInstructionA.getElementId()).isEqualTo(ELEMENT_ID_A);
  }

  @Test
  public void shouldAddMultipleStartInstructions() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .startBeforeElement(ELEMENT_ID_A)
        .startBeforeElement(ELEMENT_ID_B)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    final List<ProcessInstanceCreationStartInstruction> startInstructionList =
        request.getStartInstructions();
    assertThat(startInstructionList).hasSize(2);
    final ProcessInstanceCreationStartInstruction startInstructionA = startInstructionList.get(0);
    assertThat(startInstructionA.getElementId()).isEqualTo(ELEMENT_ID_A);
    final ProcessInstanceCreationStartInstruction startInstructionB = startInstructionList.get(1);
    assertThat(startInstructionB.getElementId()).isEqualTo(ELEMENT_ID_B);
  }

  @Test
  public void shouldAddRuntimeInstruction() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .terminateAfterElement(ELEMENT_ID_A)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    final List<ProcessInstanceCreationRuntimeInstruction> runtimeInstructionList =
        request.getRuntimeInstructions();
    assertThat(runtimeInstructionList).hasSize(1);
    final ProcessInstanceCreationTerminateInstruction runtimeInstruction =
        (ProcessInstanceCreationTerminateInstruction) runtimeInstructionList.get(0);
    assertThat(runtimeInstruction.getAfterElementId()).isEqualTo(ELEMENT_ID_A);
    assertThat(runtimeInstruction.getType()).isEqualTo("TERMINATE_PROCESS_INSTANCE");
  }

  @Test
  public void shouldAddMultipleRuntimeInstructions() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .terminateAfterElement(ELEMENT_ID_A)
        .terminateAfterElement(ELEMENT_ID_B)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    final List<ProcessInstanceCreationRuntimeInstruction> runtimeInstructionList =
        request.getRuntimeInstructions();
    assertThat(runtimeInstructionList).hasSize(2);
    final ProcessInstanceCreationTerminateInstruction runtimeInstructionA =
        (ProcessInstanceCreationTerminateInstruction) runtimeInstructionList.get(0);
    assertThat(runtimeInstructionA.getAfterElementId()).isEqualTo(ELEMENT_ID_A);
    assertThat(runtimeInstructionA.getType()).isEqualTo("TERMINATE_PROCESS_INSTANCE");
    final ProcessInstanceCreationTerminateInstruction runtimeInstructionB =
        (ProcessInstanceCreationTerminateInstruction) runtimeInstructionList.get(1);
    assertThat(runtimeInstructionB.getAfterElementId()).isEqualTo(ELEMENT_ID_B);
    assertThat(runtimeInstructionB.getType()).isEqualTo("TERMINATE_PROCESS_INSTANCE");
  }

  @Test
  public void shouldAddStubCallActivitiesInstruction() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .stubCallActivities("child-a", "child-b")
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    assertThat(request.getRuntimeInstructions())
        .hasSize(1)
        .first()
        .isInstanceOfSatisfying(
            ProcessInstanceCreationStubCallActivitiesInstruction.class,
            instruction -> {
              assertThat(instruction.getType()).isEqualTo("STUB_CALL_ACTIVITIES");
              assertThat(instruction.getProcessDefinitionIds())
                  .containsExactly("child-a", "child-b");
            });
  }

  @Test
  public void shouldCombineRepeatedStubCallActivitiesIntoOneInstruction() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .stubCallActivities("child-a")
        .terminateAfterElement("element")
        .stubCallActivities("child-b", "child-c")
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    assertThat(request.getRuntimeInstructions())
        .filteredOn(ProcessInstanceCreationStubCallActivitiesInstruction.class::isInstance)
        .singleElement()
        .isInstanceOfSatisfying(
            ProcessInstanceCreationStubCallActivitiesInstruction.class,
            instruction ->
                assertThat(instruction.getProcessDefinitionIds())
                    .containsExactly("child-a", "child-b", "child-c"));
  }

  @Test
  public void shouldAddStubCallActivitiesAndTerminateInstructions() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .terminateAfterElement(ELEMENT_ID_A)
        .stubCallActivities("child-a")
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    assertThat(request.getRuntimeInstructions())
        .hasSize(2)
        .satisfiesExactly(
            terminate ->
                assertThat(terminate)
                    .isInstanceOfSatisfying(
                        ProcessInstanceCreationTerminateInstruction.class,
                        instruction ->
                            assertThat(instruction.getAfterElementId()).isEqualTo(ELEMENT_ID_A)),
            stub ->
                assertThat(stub)
                    .isInstanceOfSatisfying(
                        ProcessInstanceCreationStubCallActivitiesInstruction.class,
                        instruction ->
                            assertThat(instruction.getProcessDefinitionIds())
                                .containsExactly("child-a")));
  }

  @Test
  public void shouldSendTypeExactlyOncePerRuntimeInstruction() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .terminateAfterElement(ELEMENT_ID_A)
        .stubCallActivities("child-a")
        .send()
        .join();

    // then
    final String rawBody = RestGatewayService.getLastRequest().getBodyAsString();
    assertThat(rawBody)
        .containsOnlyOnce("\"type\":\"TERMINATE_PROCESS_INSTANCE\"")
        .containsOnlyOnce("\"type\":\"STUB_CALL_ACTIVITIES\"");
  }

  @Test
  public void shouldRejectStubCallActivitiesWhenGrpcIsSelectedAfterTheInstruction() {
    // given
    final CreateProcessInstanceCommandStep1 command = client.newCreateInstanceCommand();
    final FinalCommandStep<ProcessInstanceEvent> stubbedCommand =
        command.processDefinitionKey(123).stubCallActivities("child-a");
    command.useGrpc();

    // when / then
    assertThatThrownBy(stubbedCommand::send)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("stubCallActivities is only supported over REST");
    assertThat(WireMock.getAllServeEvents()).isEmpty();
  }

  @Test
  public void shouldRejectStubCallActivitiesWithResult() {
    // given
    final FinalCommandStep<?> command =
        client
            .newCreateInstanceCommand()
            .processDefinitionKey(123)
            .stubCallActivities("child-a")
            .withResult();

    // when / then
    assertThatThrownBy(command::send)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("stubCallActivities is not supported with withResult()");
    assertThat(WireMock.getAllServeEvents()).isEmpty();
  }

  @Test
  public void shouldRejectStubCallActivitiesAddedAfterWithResult() {
    // given
    final CreateProcessInstanceCommandStep1.CreateProcessInstanceCommandStep3 step3 =
        client.newCreateInstanceCommand().processDefinitionKey(123);
    final FinalCommandStep<?> command = step3.withResult();

    // when
    step3.stubCallActivities("child-a");

    // then
    assertThatThrownBy(command::send)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("stubCallActivities is not supported with withResult()");
    assertThat(WireMock.getAllServeEvents()).isEmpty();
  }

  @Test
  public void shouldAddStartAndRuntimeInstructions() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .startBeforeElement(ELEMENT_ID_A)
        .terminateAfterElement(ELEMENT_ID_A)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);

    final List<ProcessInstanceCreationStartInstruction> startInstructionList =
        request.getStartInstructions();
    assertThat(startInstructionList).hasSize(1);
    assertThat(startInstructionList.get(0).getElementId()).isEqualTo(ELEMENT_ID_A);

    final List<ProcessInstanceCreationRuntimeInstruction> runtimeInstructionList =
        request.getRuntimeInstructions();
    assertThat(runtimeInstructionList).hasSize(1);
    final ProcessInstanceCreationTerminateInstruction runtimeInstruction =
        (ProcessInstanceCreationTerminateInstruction) runtimeInstructionList.get(0);
    assertThat(runtimeInstruction.getAfterElementId()).isEqualTo(ELEMENT_ID_A);
    assertThat(runtimeInstruction.getType()).isEqualTo("TERMINATE_PROCESS_INSTANCE");
  }

  @Test
  public void shouldUseDefaultTenantId() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client.newCreateInstanceCommand().bpmnProcessId("test").latestVersion().send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getTenantId()).isEqualTo(CommandWithTenantStep.DEFAULT_TENANT_IDENTIFIER);
  }

  @Test
  public void shouldAllowSpecifyingTenantIdByLatestVersionOfProcessId() {
    // given
    final String bpmnProcessId = "testProcess";
    final String tenantId = "test-tenant";
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .bpmnProcessId(bpmnProcessId)
        .latestVersion()
        .tenantId(tenantId)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getTenantId()).isEqualTo(tenantId);
  }

  @Test
  public void shouldAllowSpecifyingTenantIdByProcessIdAndVersion() {
    // given
    final String bpmnProcessId = "testProcess";
    final int version = 3;
    final String tenantId = "test-tenant";
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .bpmnProcessId(bpmnProcessId)
        .version(version)
        .tenantId(tenantId)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getTenantId()).isEqualTo(tenantId);
  }

  @Test
  public void shouldAllowSpecifyingTenantIdByProcessDefinitionKey() {
    // given
    final String customTenantId = "test-tenant";
    final Long processDefinitionKey = 1L;
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(processDefinitionKey)
        .tenantId(customTenantId)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getTenantId()).isEqualTo(customTenantId);
    assertThat(request.getProcessDefinitionKey()).isEqualTo(String.valueOf(processDefinitionKey));
  }

  @Test
  public void shouldCreateProcessInstanceWithTags() {
    // given
    final Set<String> tags = new HashSet<>(Arrays.asList("tag1", "tag2"));
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client.newCreateInstanceCommand().processDefinitionKey(123).tags(tags).send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getTags()).isEqualTo(tags);
  }

  @Test
  public void shouldCreateProcessInstanceWithBusinessId() {
    // given
    final String businessId = "order-12345";
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(123)
        .businessId(businessId)
        .send()
        .join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    Assertions.assertThat(request.getBusinessId()).isEqualTo(businessId);
  }

  @Test
  public void shouldCreateProcessInstanceByBpmnProcessIdAndVersionTag() {
    // given
    gatewayService.onCreateProcessInstanceRequest(DUMMY_RESPONSE);

    // when
    client.newCreateInstanceCommand().bpmnProcessId("testProcess").versionTag("v1").send().join();

    // then
    final ProcessInstanceCreationInstruction request =
        gatewayService.getLastRequest(ProcessInstanceCreationInstruction.class);
    assertThat(request.getProcessDefinitionKey()).isNull();
    assertThat(request.getProcessDefinitionId()).isEqualTo("testProcess");
    assertThat(request.getProcessDefinitionVersionTag()).isEqualTo("v1");
    // check processDefinitionVersion in the raw JSON to ensure it is not present. The parsed model
    // would have the default value -1 instead as the client omits null fields.
    assertThat(JsonUtil.fromJsonAsMap(RestGatewayService.getLastRequest().getBodyAsString()))
        .doesNotContainKey("processDefinitionVersion");
  }

  @Test
  public void shouldRejectNullVersionTag() {
    // when / then
    assertThatThrownBy(
            () -> client.newCreateInstanceCommand().bpmnProcessId("testProcess").versionTag(null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void shouldRejectEmptyVersionTag() {
    // when / then
    assertThatThrownBy(
            () -> client.newCreateInstanceCommand().bpmnProcessId("testProcess").versionTag(""))
        .isInstanceOf(IllegalArgumentException.class);
  }

  public static class VariableDocument {

    VariableDocument() {}

    public String getFoo() {
      return "bar";
    }
  }
}
