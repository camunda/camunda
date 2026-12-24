/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.activity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.CallActivityBuilder;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeBindingType;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/** POC (#74577): a call activity that starts its child in another tenant. */
public class CrossTenantCallActivityTest {

  static final String SALES = "sales";
  static final String BILLING = "billing";

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withMultiTenancyChecksEnabled(true)
          .withFeatureFlags(flags -> flags.setEnableCrossTenantCallActivities(true));

  @ClassRule
  public static final EngineRule ENGINE_FLAG_OFF =
      EngineRule.singlePartition().withMultiTenancyChecksEnabled(true);

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  private String parentId() {
    return "parent-" + helper.getBpmnProcessId();
  }

  private String childId() {
    return "child-" + helper.getBpmnProcessId();
  }

  private BpmnModelInstance parent(final Consumer<CallActivityBuilder> callActivity) {
    return Bpmn.createExecutableProcess(parentId())
        .startEvent()
        .callActivity("call", c -> callActivity.accept(c.zeebeProcessId(childId())))
        .endEvent()
        .done();
  }

  private BpmnModelInstance child() {
    return Bpmn.createExecutableProcess(childId())
        .startEvent()
        .serviceTask("task", t -> t.zeebeJobType(helper.getJobType()))
        .endEvent()
        .done();
  }

  private static void deploy(
      final EngineRule engine, final String tenantId, final BpmnModelInstance model) {
    engine.deployment().withXmlResource(model).withTenantId(tenantId).deploy();
  }

  private static long startParent(
      final EngineRule engine, final String processId, final Map<String, Object> variables) {
    return engine
        .processInstance()
        .ofBpmnProcessId(processId)
        .withTenantId(SALES)
        .withVariables(variables)
        .create();
  }

  private static Record<ProcessInstanceRecordValue> childActivated(final long parentKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withParentProcessInstanceKey(parentKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst();
  }

  private static IncidentRecordValue incident(final long parentKey) {
    return RecordingExporter.incidentRecords(IncidentIntent.CREATED)
        .withProcessInstanceKey(parentKey)
        .getFirst()
        .getValue();
  }

  @Test
  public void shouldCreateChildInTargetTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeTenantId(BILLING)));
    deploy(ENGINE, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of());

    // then
    final var child = childActivated(parentKey);
    assertThat(child.getValue().getTenantId()).isEqualTo(BILLING);
    assertThat(child.getValue().getBpmnProcessId()).isEqualTo(childId());
    assertThat(child.getValue().getRootProcessInstanceKey()).isEqualTo(parentKey);
  }

  @Test
  public void shouldCompleteParentAfterChildInTargetTenantCompletes() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeTenantId(BILLING)));
    deploy(ENGINE, BILLING, child());
    final long parentKey = startParent(ENGINE, parentId(), Map.of());
    final long childKey = childActivated(parentKey).getKey();

    // when
    ENGINE
        .job()
        .ofInstance(childKey)
        .withType(helper.getJobType())
        .withAuthorizedTenantIds(BILLING)
        .withVariables(Map.of("invoiceId", "INV-1"))
        .complete();

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(parentKey)
                .withElementType(BpmnElementType.PROCESS)
                .getFirst()
                .getValue()
                .getTenantId())
        .isEqualTo(SALES);
    assertThat(
            RecordingExporter.variableRecords()
                .withProcessInstanceKey(parentKey)
                .withName("invoiceId")
                .getFirst()
                .getValue()
                .getTenantId())
        .isEqualTo(SALES);
  }

  @Test
  public void shouldResolveTargetTenantFromExpression() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeTenantIdExpression("target")));
    deploy(ENGINE, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of("target", BILLING));

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
  }

  @Test
  public void shouldCallInOwnTenantWithoutTargetTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> {}));
    deploy(ENGINE, SALES, child());

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(SALES);
  }

  @Test
  public void shouldTreatOwnTenantAsSameTenantCallWhenFlagIsOff() {
    // given
    deploy(ENGINE_FLAG_OFF, SALES, parent(c -> c.zeebeTenantId(SALES)));
    deploy(ENGINE_FLAG_OFF, SALES, child());

    // when
    final long parentKey = startParent(ENGINE_FLAG_OFF, parentId(), Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(SALES);
  }

  @Test
  public void shouldRefuseOtherTenantWhenFlagIsOff() {
    // given
    deploy(ENGINE_FLAG_OFF, SALES, parent(c -> c.zeebeTenantId(BILLING)));
    deploy(ENGINE_FLAG_OFF, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE_FLAG_OFF, parentId(), Map.of());

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage())
        .isEqualTo("Cross-tenant call activities are not enabled");
  }

  @Test
  public void shouldCreateIncidentWhenProcessNotFoundInTargetTenant() {
    // given: the child exists only in the caller's tenant
    deploy(ENGINE, SALES, parent(c -> c.zeebeTenantId(BILLING)));
    deploy(ENGINE, SALES, child());

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of());

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage()).contains("in tenant 'billing'");
  }

  @Test
  public void shouldCreateIncidentForNonStringTargetTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeTenantIdExpression("target")));

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of("target", 42));

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(incident.getErrorMessage()).contains("tenant id expression");
  }

  @Test
  public void shouldCreateIncidentForEmptyTargetTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeTenantIdExpression("target")));

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of("target", ""));

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(incident.getErrorMessage()).contains("tenant id expression");
  }

  @Test
  public void shouldCreateIncidentForDeploymentBindingWithOtherTenant() {
    // given: deploy-time validation requires the called process in the same deployment
    ENGINE
        .deployment()
        .withXmlResource(
            "parent.bpmn",
            parent(c -> c.zeebeTenantId(BILLING).zeebeBindingType(ZeebeBindingType.deployment)))
        .withXmlResource("child.bpmn", child())
        .withTenantId(SALES)
        .deploy();
    deploy(ENGINE, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of());

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage())
        .contains("binding type 'deployment' cannot call a process in another tenant");
  }

  @Test
  public void shouldLookUpVersionTagInTargetTenant() {
    // given: the same process id and version tag exist in both tenants
    deploy(
        ENGINE,
        SALES,
        parent(
            c ->
                c.zeebeTenantId(BILLING)
                    .zeebeBindingType(ZeebeBindingType.versionTag)
                    .zeebeVersionTag("v1")));
    final var taggedChild =
        Bpmn.createExecutableProcess(childId())
            .versionTag("v1")
            .startEvent()
            .serviceTask("task", t -> t.zeebeJobType(helper.getJobType()))
            .endEvent()
            .done();
    deploy(ENGINE, SALES, taggedChild);
    deploy(ENGINE, BILLING, taggedChild);

    // when
    final long parentKey = startParent(ENGINE, parentId(), Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
  }
}
