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
package io.camunda.client.impl.util;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.api.search.enums.AgentInstanceDocumentDelivery;
import io.camunda.client.api.search.enums.AuditLogEntityTypeEnum;
import io.camunda.client.api.search.enums.BatchOperationErrorType;
import io.camunda.client.api.search.enums.BatchOperationItemState;
import io.camunda.client.api.search.enums.BatchOperationState;
import io.camunda.client.api.search.enums.BatchOperationType;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.enums.MessageSubscriptionState;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.search.enums.PermissionType;
import io.camunda.client.api.search.enums.ProcessDefinitionState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.enums.ResourceType;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.protocol.rest.AgentInstanceDocumentDeliveryEnum;
import io.camunda.client.protocol.rest.BatchOperationError;
import io.camunda.client.protocol.rest.BatchOperationItemResponse;
import io.camunda.client.protocol.rest.BatchOperationStateEnum;
import io.camunda.client.protocol.rest.BatchOperationTypeEnum;
import io.camunda.client.protocol.rest.CaseStageStateEnum;
import io.camunda.client.protocol.rest.CaseStateEnum;
import io.camunda.client.protocol.rest.IncidentErrorTypeEnum;
import io.camunda.client.protocol.rest.IncidentStateEnum;
import io.camunda.client.protocol.rest.MessageSubscriptionStateEnum;
import io.camunda.client.protocol.rest.ProcessDefinitionResult;
import io.camunda.client.protocol.rest.UserTaskStateEnum;
import org.junit.jupiter.api.Test;

public class EnumUtilTest {

  @Test
  public void shouldConvertAuditLogEntityType() {
    for (final AuditLogEntityTypeEnum value : AuditLogEntityTypeEnum.values()) {
      final io.camunda.client.protocol.rest.AuditLogEntityTypeEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.AuditLogEntityTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == AuditLogEntityTypeEnum.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(
                io.camunda.client.protocol.rest.AuditLogEntityTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.AuditLogEntityTypeEnum protocolValue :
        io.camunda.client.protocol.rest.AuditLogEntityTypeEnum.values()) {
      final AuditLogEntityTypeEnum value =
          EnumUtil.convert(protocolValue, AuditLogEntityTypeEnum.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.AuditLogEntityTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(AuditLogEntityTypeEnum.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertOwnerType() {

    for (final OwnerType value : OwnerType.values()) {
      final io.camunda.client.protocol.rest.OwnerTypeEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.OwnerTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == OwnerType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(io.camunda.client.protocol.rest.OwnerTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.OwnerTypeEnum protocolValue :
        io.camunda.client.protocol.rest.OwnerTypeEnum.values()) {
      final OwnerType value = EnumUtil.convert(protocolValue, OwnerType.class);
      assertThat(value).isNotNull();
      if (protocolValue == io.camunda.client.protocol.rest.OwnerTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(OwnerType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertPermissionType() {

    for (final PermissionType value : PermissionType.values()) {
      final io.camunda.client.protocol.rest.PermissionTypeEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.PermissionTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == PermissionType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(io.camunda.client.protocol.rest.PermissionTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.PermissionTypeEnum protocolValue :
        io.camunda.client.protocol.rest.PermissionTypeEnum.values()) {
      final PermissionType value = EnumUtil.convert(protocolValue, PermissionType.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.PermissionTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(PermissionType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertAgentInstanceDocumentDelivery() {

    for (final AgentInstanceDocumentDelivery value : AgentInstanceDocumentDelivery.values()) {
      final AgentInstanceDocumentDeliveryEnum protocolValue =
          EnumUtil.convert(value, AgentInstanceDocumentDeliveryEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == AgentInstanceDocumentDelivery.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(AgentInstanceDocumentDeliveryEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final AgentInstanceDocumentDeliveryEnum protocolValue :
        AgentInstanceDocumentDeliveryEnum.values()) {
      final AgentInstanceDocumentDelivery value =
          EnumUtil.convert(protocolValue, AgentInstanceDocumentDelivery.class);
      assertThat(value).isNotNull();
      if (protocolValue == AgentInstanceDocumentDeliveryEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(AgentInstanceDocumentDelivery.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertCaseState() {

    for (final CaseState value : CaseState.values()) {
      final CaseStateEnum protocolValue = EnumUtil.convert(value, CaseStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == CaseState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(CaseStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final CaseStateEnum protocolValue : CaseStateEnum.values()) {
      final CaseState value = EnumUtil.convert(protocolValue, CaseState.class);
      assertThat(value).isNotNull();
      if (protocolValue == CaseStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(CaseState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertCaseStageState() {

    for (final CaseStageState value : CaseStageState.values()) {
      final CaseStageStateEnum protocolValue = EnumUtil.convert(value, CaseStageStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == CaseStageState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(CaseStageStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final CaseStageStateEnum protocolValue : CaseStageStateEnum.values()) {
      final CaseStageState value = EnumUtil.convert(protocolValue, CaseStageState.class);
      assertThat(value).isNotNull();
      if (protocolValue == CaseStageStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(CaseStageState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertProcessInstanceState() {

    for (final ProcessInstanceState value : ProcessInstanceState.values()) {
      final io.camunda.client.protocol.rest.ProcessInstanceStateEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.ProcessInstanceStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == ProcessInstanceState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(
                io.camunda.client.protocol.rest.ProcessInstanceStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.ProcessInstanceStateEnum protocolValue :
        io.camunda.client.protocol.rest.ProcessInstanceStateEnum.values()) {
      final ProcessInstanceState value =
          EnumUtil.convert(protocolValue, ProcessInstanceState.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.ProcessInstanceStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(ProcessInstanceState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertResourceType() {

    for (final ResourceType value : ResourceType.values()) {
      final io.camunda.client.protocol.rest.ResourceTypeEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.ResourceTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == ResourceType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(io.camunda.client.protocol.rest.ResourceTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.ResourceTypeEnum protocolValue :
        io.camunda.client.protocol.rest.ResourceTypeEnum.values()) {
      final ResourceType value = EnumUtil.convert(protocolValue, ResourceType.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.ResourceTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(ResourceType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertElementInstanceResultType() {

    for (final ElementInstanceType value : ElementInstanceType.values()) {
      final io.camunda.client.protocol.rest.ElementInstanceResult.TypeEnum protocolValue =
          EnumUtil.convert(
              value, io.camunda.client.protocol.rest.ElementInstanceResult.TypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == ElementInstanceType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(
                io.camunda.client.protocol.rest.ElementInstanceResult.TypeEnum
                    .UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.ElementInstanceResult.TypeEnum protocolValue :
        io.camunda.client.protocol.rest.ElementInstanceResult.TypeEnum.values()) {
      final ElementInstanceType value = EnumUtil.convert(protocolValue, ElementInstanceType.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.ElementInstanceResult.TypeEnum
              .UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(ElementInstanceType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertElementInstanceFilterType() {

    for (final ElementInstanceType value : ElementInstanceType.values()) {
      final io.camunda.client.protocol.rest.ElementInstanceFilter.TypeEnum protocolValue =
          EnumUtil.convert(
              value, io.camunda.client.protocol.rest.ElementInstanceFilter.TypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == ElementInstanceType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(
                io.camunda.client.protocol.rest.ElementInstanceFilter.TypeEnum
                    .UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.ElementInstanceFilter.TypeEnum protocolValue :
        io.camunda.client.protocol.rest.ElementInstanceFilter.TypeEnum.values()) {
      final ElementInstanceType value = EnumUtil.convert(protocolValue, ElementInstanceType.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.ElementInstanceFilter.TypeEnum
              .UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(ElementInstanceType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertElementInstanceFilterState() {

    for (final ElementInstanceState value : ElementInstanceState.values()) {
      final io.camunda.client.protocol.rest.ElementInstanceStateEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.ElementInstanceStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == ElementInstanceState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(
                io.camunda.client.protocol.rest.ElementInstanceStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.ElementInstanceStateEnum protocolValue :
        io.camunda.client.protocol.rest.ElementInstanceStateEnum.values()) {
      final ElementInstanceState value =
          EnumUtil.convert(protocolValue, ElementInstanceState.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.ElementInstanceStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(ElementInstanceState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertProcessDefinitionResultState() {

    for (final ProcessDefinitionState value : ProcessDefinitionState.values()) {
      // when
      final ProcessDefinitionResult.StateEnum protocolValue =
          EnumUtil.convert(value, ProcessDefinitionResult.StateEnum.class);

      // then
      assertThat(protocolValue).isNotNull();
      if (value == ProcessDefinitionState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(ProcessDefinitionResult.StateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final ProcessDefinitionResult.StateEnum protocolValue :
        ProcessDefinitionResult.StateEnum.values()) {
      // when
      final ProcessDefinitionState value =
          EnumUtil.convert(protocolValue, ProcessDefinitionState.class);

      // then
      assertThat(value).isNotNull();
      if (protocolValue == ProcessDefinitionResult.StateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(ProcessDefinitionState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertIncidentResultState() {

    for (final IncidentState value : IncidentState.values()) {
      final IncidentStateEnum protocolValue = EnumUtil.convert(value, IncidentStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == IncidentState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(IncidentStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final IncidentStateEnum protocolValue : IncidentStateEnum.values()) {
      final IncidentState value = EnumUtil.convert(protocolValue, IncidentState.class);
      assertThat(value).isNotNull();
      if (protocolValue == IncidentStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(IncidentState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertIncidentResultErrorType() {

    for (final IncidentErrorType value : IncidentErrorType.values()) {
      final IncidentErrorTypeEnum protocolValue =
          EnumUtil.convert(value, IncidentErrorTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == IncidentErrorType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(IncidentErrorTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final IncidentErrorTypeEnum protocolValue : IncidentErrorTypeEnum.values()) {
      final IncidentErrorType value = EnumUtil.convert(protocolValue, IncidentErrorType.class);
      assertThat(value).isNotNull();
      if (protocolValue == IncidentErrorTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(IncidentErrorType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertIncidentFilterState() {

    for (final IncidentState value : IncidentState.values()) {
      final io.camunda.client.protocol.rest.IncidentStateEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.IncidentStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == IncidentState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(io.camunda.client.protocol.rest.IncidentStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.IncidentStateEnum protocolValue :
        io.camunda.client.protocol.rest.IncidentStateEnum.values()) {
      final IncidentState value = EnumUtil.convert(protocolValue, IncidentState.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.IncidentStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(IncidentState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertIncidentFilterErrorType() {

    for (final IncidentErrorType value : IncidentErrorType.values()) {
      final io.camunda.client.protocol.rest.IncidentErrorTypeEnum protocolValue =
          EnumUtil.convert(value, io.camunda.client.protocol.rest.IncidentErrorTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == IncidentErrorType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(
                io.camunda.client.protocol.rest.IncidentErrorTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final io.camunda.client.protocol.rest.IncidentErrorTypeEnum protocolValue :
        io.camunda.client.protocol.rest.IncidentErrorTypeEnum.values()) {
      final IncidentErrorType value = EnumUtil.convert(protocolValue, IncidentErrorType.class);
      assertThat(value).isNotNull();
      if (protocolValue
          == io.camunda.client.protocol.rest.IncidentErrorTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(IncidentErrorType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertUserTaskResultState() {

    for (final UserTaskState value : UserTaskState.values()) {
      final UserTaskStateEnum protocolValue = EnumUtil.convert(value, UserTaskStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == UserTaskState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(UserTaskStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final UserTaskStateEnum protocolValue : UserTaskStateEnum.values()) {
      final UserTaskState value = EnumUtil.convert(protocolValue, UserTaskState.class);
      assertThat(value).isNotNull();
      if (protocolValue == UserTaskStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(UserTaskState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertUserTaskFilterState() {

    for (final UserTaskState value : UserTaskState.values()) {
      final UserTaskStateEnum protocolValue = EnumUtil.convert(value, UserTaskStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == UserTaskState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(UserTaskStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final UserTaskStateEnum protocolValue : UserTaskStateEnum.values()) {
      final UserTaskState value = EnumUtil.convert(protocolValue, UserTaskState.class);
      assertThat(value).isNotNull();
      if (protocolValue == UserTaskStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(UserTaskState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertBatchOperationState() {

    for (final BatchOperationState value : BatchOperationState.values()) {
      final BatchOperationStateEnum protocolValue =
          EnumUtil.convert(value, BatchOperationStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == BatchOperationState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(BatchOperationStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final BatchOperationStateEnum protocolValue : BatchOperationStateEnum.values()) {
      final BatchOperationState value = EnumUtil.convert(protocolValue, BatchOperationState.class);
      assertThat(value).isNotNull();
      if (protocolValue == BatchOperationStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(BatchOperationState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertBatchOperationItemState() {

    for (final BatchOperationItemState value : BatchOperationItemState.values()) {
      final BatchOperationItemResponse.StateEnum protocolValue =
          EnumUtil.convert(value, BatchOperationItemResponse.StateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == BatchOperationItemState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue)
            .isEqualTo(BatchOperationItemResponse.StateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final BatchOperationItemResponse.StateEnum protocolValue :
        BatchOperationItemResponse.StateEnum.values()) {
      final BatchOperationItemState value =
          EnumUtil.convert(protocolValue, BatchOperationItemState.class);
      assertThat(value).isNotNull();
      if (protocolValue == BatchOperationItemResponse.StateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(BatchOperationItemState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertBatchOperationType() {

    for (final BatchOperationType value : BatchOperationType.values()) {
      final BatchOperationTypeEnum protocolValue =
          EnumUtil.convert(value, BatchOperationTypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == BatchOperationType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(BatchOperationTypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final BatchOperationTypeEnum protocolValue : BatchOperationTypeEnum.values()) {
      final BatchOperationType value = EnumUtil.convert(protocolValue, BatchOperationType.class);
      assertThat(value).isNotNull();
      if (protocolValue == BatchOperationTypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(BatchOperationType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertBatchOperationErrorType() {

    for (final BatchOperationErrorType value : BatchOperationErrorType.values()) {
      final BatchOperationError.TypeEnum protocolValue =
          EnumUtil.convert(value, BatchOperationError.TypeEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == BatchOperationErrorType.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(BatchOperationError.TypeEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final BatchOperationError.TypeEnum protocolValue : BatchOperationError.TypeEnum.values()) {
      final BatchOperationErrorType value =
          EnumUtil.convert(protocolValue, BatchOperationErrorType.class);
      assertThat(value).isNotNull();
      if (protocolValue == BatchOperationError.TypeEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(BatchOperationErrorType.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }

  @Test
  public void shouldConvertMessageSubscriptionState() {

    for (final MessageSubscriptionState value : MessageSubscriptionState.values()) {
      final MessageSubscriptionStateEnum protocolValue =
          EnumUtil.convert(value, MessageSubscriptionStateEnum.class);
      assertThat(protocolValue).isNotNull();
      if (value == MessageSubscriptionState.UNKNOWN_ENUM_VALUE) {
        assertThat(protocolValue).isEqualTo(MessageSubscriptionStateEnum.UNKNOWN_DEFAULT_OPEN_API);
      } else {
        assertThat(protocolValue.name()).isEqualTo(value.name());
      }
    }

    for (final MessageSubscriptionStateEnum protocolValue : MessageSubscriptionStateEnum.values()) {
      final MessageSubscriptionState value =
          EnumUtil.convert(protocolValue, MessageSubscriptionState.class);
      assertThat(value).isNotNull();
      if (protocolValue == MessageSubscriptionStateEnum.UNKNOWN_DEFAULT_OPEN_API) {
        assertThat(value).isEqualTo(MessageSubscriptionState.UNKNOWN_ENUM_VALUE);
      } else {
        assertThat(value.name()).isEqualTo(protocolValue.name());
      }
    }
  }
}
