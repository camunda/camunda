/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.activity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.CallActivityBuilder;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeBindingType;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * POC (#74577): a call activity that starts its child in another tenant.
 *
 * <p>The main engine runs with multi-tenancy, authorizations and the feature flag on. Each tenant
 * has its own user, who is a member of that tenant only, so every cross-tenant call here also shows
 * that the user who starts the parent needs no rights on the called tenant.
 */
public class CrossTenantCallActivityTest {

  public static final String SALES = "sales";
  public static final String BILLING = "billing";

  public static final ConfiguredUser SALES_USER = newUser();
  public static final ConfiguredUser BILLING_USER = newUser();

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withIdentitySetup()
          .withAuthorizationsEnabled(true)
          .withMultiTenancyChecksEnabled(true)
          .withFeatureFlags(flags -> flags.setEnableCrossTenantCallActivities(true))
          .withSecurityConfig(
              cfg -> cfg.getInitialization().setUsers(List.of(SALES_USER, BILLING_USER)))
          .withSecurityConfig(
              cfg -> {
                final var defaultRoles = new HashMap<>(cfg.getInitialization().getDefaultRoles());
                defaultRoles.put(
                    "admin",
                    Map.of("users", List.of(SALES_USER.getUsername(), BILLING_USER.getUsername())));
                cfg.getInitialization().setDefaultRoles(defaultRoles);
              });

  @ClassRule
  public static final EngineRule ENGINE_FLAG_OFF =
      EngineRule.singlePartition().withMultiTenancyChecksEnabled(true);

  @ClassRule
  public static final EngineRule ENGINE_AUTHORIZATIONS_OFF =
      EngineRule.singlePartition()
          .withMultiTenancyChecksEnabled(true)
          .withFeatureFlags(flags -> flags.setEnableCrossTenantCallActivities(true));

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @BeforeClass
  public static void createTenants() {
    for (final var tenant : Map.of(SALES, SALES_USER, BILLING, BILLING_USER).entrySet()) {
      ENGINE.tenant().newTenant().withTenantId(tenant.getKey()).withName(tenant.getKey()).create();
      ENGINE
          .tenant()
          .addEntity(tenant.getKey())
          .withEntityType(EntityType.USER)
          .withEntityId(tenant.getValue().getUsername())
          .add();
    }
  }

  // --- feature switches -------------------------------------------------------------------------

  @Test
  public void shouldRefuseOtherTenantWhenFlagIsOff() {
    // given
    deploy(ENGINE_FLAG_OFF, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE_FLAG_OFF, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE_FLAG_OFF, Map.of());

    // then
    assertIncident(parentKey, "Cross-tenant call activities are not enabled");
  }

  @Test
  public void shouldRefuseOtherTenantWhenAuthorizationsAreOff() {
    // given
    deploy(
        ENGINE_AUTHORIZATIONS_OFF, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE_AUTHORIZATIONS_OFF, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE_AUTHORIZATIONS_OFF, Map.of());

    // then
    assertIncident(parentKey, "Cross-tenant call activities require authorizations to be enabled");
  }

  // --- calling into the target tenant -----------------------------------------------------------

  @Test
  public void shouldCreateChildInTargetTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    final var child = childActivated(parentKey);
    assertThat(child.getValue().getTenantId()).isEqualTo(BILLING);
    assertThat(child.getValue().getBpmnProcessId()).isEqualTo(childId());
    assertThat(child.getValue().getRootProcessInstanceKey()).isEqualTo(parentKey);
  }

  @Test
  public void shouldCompleteParentAfterChildInTargetTenantCompletes() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());
    final long parentKey = startParent(ENGINE, Map.of());
    final long childKey = childActivated(parentKey).getKey();

    // when
    completeChildJob(childKey, Map.of("invoiceId", "INV-1"));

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
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessIdExpression(childIn("target"))));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of("target", BILLING));

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
  }

  @Test
  public void shouldCallInOwnTenantWithoutTargetTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> {}));
    deploy(ENGINE, SALES, child());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(SALES);
  }

  @Test
  public void shouldNeedNoGrantWhenOwnTenantIsModelled() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(SALES + "/" + childId())));
    deploy(ENGINE, SALES, child());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(SALES);
  }

  @Test
  public void shouldCreateIncidentWhenProcessNotFoundInTargetTenant() {
    // given: the child exists only in the caller's tenant
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, SALES, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage()).contains("in tenant 'billing'");
  }

  @Test
  public void shouldCreateIncidentForEmptyTenantBeforeSeparator() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessIdExpression(childIn("target"))));

    // when
    final long parentKey = startParent(ENGINE, Map.of("target", ""));

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(incident.getErrorMessage())
        .contains("to be '<processId>' or '<tenantId>/<processId>'");
  }

  @Test
  public void shouldCreateIncidentForEmptyProcessIdAfterSeparator() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessIdExpression("target + \"/\"")));

    // when
    final long parentKey = startParent(ENGINE, Map.of("target", BILLING));

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(incident.getErrorMessage())
        .contains("to be '<processId>' or '<tenantId>/<processId>'");
  }

  @Test
  public void shouldCreateIncidentForWildcardProcessId() {
    // given: a wildcard names grants, never a process to call
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/*")));

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    final var incident = incident(parentKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(incident.getErrorMessage())
        .contains("to be '<processId>' or '<tenantId>/<processId>'");
  }

  @Test
  public void shouldRejectDeploymentBindingWithOtherTenantAtDeployTime() {
    // given: the deployment binding needs the called process in the same deployment, and a
    // tenant-qualified process id never matches a process of the deployment
    final var calledProcessId = BILLING + "/" + childId();

    // when
    final var rejection =
        ENGINE
            .deployment()
            .withXmlResource(
                "parent.bpmn",
                parent(
                    c ->
                        c.zeebeProcessId(calledProcessId)
                            .zeebeBindingType(ZeebeBindingType.deployment)))
            .withXmlResource("child.bpmn", child())
            .withTenantId(SALES)
            .expectRejection()
            .deploy(SALES_USER.getUsername());

    // then
    assertThat(rejection.getRejectionReason())
        .contains(
            "Expected to find process with id '%s' in current deployment"
                .formatted(calledProcessId));
  }

  @Test
  public void shouldLookUpVersionTagInTargetTenant() {
    // given: the same process id and version tag exist in both tenants
    deploy(
        ENGINE,
        SALES,
        parent(
            c ->
                c.zeebeProcessId(BILLING + "/" + childId())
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
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
  }

  // --- grants -----------------------------------------------------------------------------------

  @Test
  public void shouldRefuseWithoutGrant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertIncident(
        parentKey,
        "Process `%s` in tenant `billing` is not callable from `sales/%s`"
            .formatted(childId(), parentId()));
  }

  @Test
  public void shouldCallWithCalleeWildcard() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/*");

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
  }

  @Test
  public void shouldRefuseGrantForOtherCaller() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/other-process", BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(incident(parentKey).getErrorMessage()).contains("is not callable from");
  }

  @Test
  public void shouldRefuseCalleeWildcardOfOtherTenant() {
    // given: the wildcard covers the caller's own tenant, not the target tenant
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), SALES + "/*");

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(incident(parentKey).getErrorMessage()).contains("is not callable from");
  }

  @Test
  public void shouldNotLetTheCalleeGrantTheReverseDirection() {
    // given: billing's process may call sales' process, not the other way round
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(BILLING + "/" + childId(), SALES + "/" + parentId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(incident(parentKey).getErrorMessage()).contains("is not callable from");
  }

  @Test
  public void shouldCallAfterGrantAddedAndIncidentResolved() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    final long parentKey = startParent(ENGINE, Map.of());
    final long incidentKey =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(parentKey)
            .getFirst()
            .getKey();

    // when
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());
    ENGINE.incident().ofInstance(parentKey).withKey(incidentKey).resolve(SALES_USER.getUsername());

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
  }

  @Test
  public void shouldRefuseAgainOnRetryWithoutGrant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    final long parentKey = startParent(ENGINE, Map.of());
    final long incidentKey =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(parentKey)
            .getFirst()
            .getKey();

    // when
    ENGINE.incident().ofInstance(parentKey).withKey(incidentKey).resolve(SALES_USER.getUsername());

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.CREATED)
                .withProcessInstanceKey(parentKey)
                .limit(2))
        .hasSize(2)
        .allSatisfy(
            incident ->
                assertThat(incident.getValue().getErrorMessage()).contains("is not callable from"));
  }

  // --- the call hierarchy across tenants ----------------------------------------------------

  @Test
  public void shouldCatchBpmnErrorThrownByChildInOtherTenant() {
    // given
    deploy(
        ENGINE,
        SALES,
        Bpmn.createExecutableProcess(parentId())
            .startEvent()
            .callActivity("call", c -> c.zeebeProcessId(BILLING + "/" + childId()))
            .boundaryEvent("caught", b -> b.error("INVOICE_FAILED"))
            .endEvent()
            .moveToActivity("call")
            .endEvent()
            .done());
    deploy(
        ENGINE,
        BILLING,
        Bpmn.createExecutableProcess(childId())
            .startEvent()
            .endEvent("fail", e -> e.error("INVOICE_FAILED"))
            .done());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    final var caught =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withProcessInstanceKey(parentKey)
            .withElementId("caught")
            .getFirst();
    assertThat(caught.getValue().getTenantId()).isEqualTo(SALES);
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(parentKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldCatchEscalationThrownByChildInOtherTenant() {
    // given
    deploy(
        ENGINE,
        SALES,
        Bpmn.createExecutableProcess(parentId())
            .startEvent()
            .callActivity("call", c -> c.zeebeProcessId(BILLING + "/" + childId()))
            .boundaryEvent("escalated", b -> b.escalation("NEEDS_APPROVAL"))
            .endEvent()
            .moveToActivity("call")
            .endEvent()
            .done());
    deploy(
        ENGINE,
        BILLING,
        Bpmn.createExecutableProcess(childId())
            .startEvent()
            .intermediateThrowEvent("throw", e -> e.escalation("NEEDS_APPROVAL"))
            .endEvent()
            .done());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(parentKey)
                .withElementId("escalated")
                .getFirst()
                .getValue()
                .getTenantId())
        .isEqualTo(SALES);
  }

  @Test
  public void shouldTerminateChildInOtherTenantWhenParentIsCanceled() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());
    final long parentKey = startParent(ENGINE, Map.of());
    final long childKey = childActivated(parentKey).getKey();

    // when
    ENGINE.processInstance().withInstanceKey(parentKey).cancel(SALES_USER.getUsername());

    // then
    final var terminated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
            .withProcessInstanceKey(childKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(terminated.getValue().getTenantId()).isEqualTo(BILLING);
  }

  @Test
  public void shouldKeepRunningChildAfterGrantIsRevoked() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    final long grantKey = grant(SALES + "/" + parentId(), BILLING + "/" + childId());
    final long parentKey = startParent(ENGINE, Map.of());
    final long childKey = childActivated(parentKey).getKey();

    // when
    ENGINE.authorization().deleteAuthorization(grantKey).delete(SALES_USER.getUsername());
    completeChildJob(childKey, Map.of());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(parentKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldCheckEachMultiInstanceElementOnItsOwn() {
    // given: one call activity fans out into two tenants, only one of them is granted
    deploy(
        ENGINE,
        SALES,
        parent(
            c ->
                c.zeebeProcessIdExpression(childIn("tenant"))
                    .multiInstance(
                        m ->
                            m.zeebeInputCollectionExpression("tenants")
                                .zeebeInputElement("tenant"))));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());

    // when
    final long parentKey = startParent(ENGINE, Map.of("tenants", List.of(BILLING, "hr")));

    // then
    assertThat(childActivated(parentKey).getValue().getTenantId()).isEqualTo(BILLING);
    assertThat(incident(parentKey).getErrorMessage())
        .isEqualTo(
            "Process `%s` in tenant `hr` is not callable from `sales/%s`"
                .formatted(childId(), parentId()));
  }

  @Test
  public void shouldCheckEveryHopOfAChainAcrossTenants() {
    // given: sales calls billing, which calls back into sales
    final var middleId = "middle-" + helper.getBpmnProcessId();
    final var leafId = "leaf-" + helper.getBpmnProcessId();
    deploy(
        ENGINE,
        SALES,
        Bpmn.createExecutableProcess(parentId())
            .startEvent()
            .callActivity("call", c -> c.zeebeProcessId(BILLING + "/" + middleId))
            .endEvent()
            .done());
    deploy(
        ENGINE,
        BILLING,
        Bpmn.createExecutableProcess(middleId)
            .startEvent()
            .callActivity("call-back", c -> c.zeebeProcessId(SALES + "/" + leafId))
            .endEvent()
            .done());
    deploy(
        ENGINE,
        SALES,
        Bpmn.createExecutableProcess(leafId)
            .startEvent()
            .serviceTask("task", t -> t.zeebeJobType(helper.getJobType()))
            .endEvent()
            .done());
    grant(SALES + "/" + parentId(), BILLING + "/" + middleId);

    // when: only the first hop is granted
    final long parentKey = startParent(ENGINE, Map.of());
    final long middleKey = childActivated(parentKey).getKey();

    // then: the second hop is refused on its own
    assertThat(incident(middleKey).getErrorMessage())
        .isEqualTo(
            "Process `%s` in tenant `sales` is not callable from `billing/%s`"
                .formatted(leafId, middleId));

    // when: the second hop is granted and the incident retried
    grant(BILLING + "/" + middleId, SALES + "/" + leafId);
    final long incidentKey =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(middleKey)
            .getFirst()
            .getKey();
    ENGINE
        .incident()
        .ofInstance(middleKey)
        .withKey(incidentKey)
        .resolve(BILLING_USER.getUsername());

    // then: the leaf runs in sales and still belongs to the root in sales
    final var leaf = childActivated(middleKey).getValue();
    assertThat(leaf.getTenantId()).isEqualTo(SALES);
    assertThat(leaf.getRootProcessInstanceKey()).isEqualTo(parentKey);
  }

  @Test
  public void shouldMigrateParentWhileChildRunsInOtherTenant() {
    // given
    deploy(ENGINE, SALES, parent(c -> c.zeebeProcessId(BILLING + "/" + childId())));
    deploy(ENGINE, BILLING, child());
    grant(SALES + "/" + parentId(), BILLING + "/" + childId());
    final long parentKey = startParent(ENGINE, Map.of());
    final long childKey = childActivated(parentKey).getKey();
    final long targetKey =
        ENGINE
            .deployment()
            .withXmlResource(
                Bpmn.createExecutableProcess(parentId())
                    .startEvent()
                    .callActivity("call", c -> c.zeebeProcessId(BILLING + "/" + childId()))
                    .userTask("after")
                    .endEvent()
                    .done())
            .withTenantId(SALES)
            .deploy(SALES_USER.getUsername())
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(parentKey)
        .migration()
        .withTargetProcessDefinitionKey(targetKey)
        .addMappingInstruction("call", "call")
        .migrate(SALES_USER.getUsername());
    completeChildJob(childKey, Map.of());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .withProcessInstanceKey(parentKey)
                .withElementId("after")
                .getFirst()
                .getValue()
                .getProcessDefinitionKey())
        .isEqualTo(targetKey);
  }

  // --- helpers ----------------------------------------------------------------------------------

  String parentId() {
    return "parent-" + helper.getBpmnProcessId();
  }

  String childId() {
    return "child-" + helper.getBpmnProcessId();
  }

  /** FEEL for the child's process id in the tenant held by the given variable. */
  String childIn(final String tenantVariable) {
    return tenantVariable + " + \"/" + childId() + "\"";
  }

  BpmnModelInstance parent(final Consumer<CallActivityBuilder> callActivity) {
    return Bpmn.createExecutableProcess(parentId())
        .startEvent()
        .callActivity("call", c -> callActivity.accept(c.zeebeProcessId(childId())))
        .endEvent()
        .done();
  }

  BpmnModelInstance child() {
    return Bpmn.createExecutableProcess(childId())
        .startEvent()
        .serviceTask("task", t -> t.zeebeJobType(helper.getJobType()))
        .endEvent()
        .done();
  }

  static void deploy(
      final EngineRule engine, final String tenantId, final BpmnModelInstance model) {
    final var deployment = engine.deployment().withXmlResource(model).withTenantId(tenantId);
    if (engine == ENGINE) {
      deployment.deploy(userOf(tenantId));
    } else {
      deployment.deploy();
    }
  }

  long startParent(final EngineRule engine, final Map<String, Object> variables) {
    final var creation =
        engine
            .processInstance()
            .ofBpmnProcessId(parentId())
            .withTenantId(SALES)
            .withVariables(variables);
    return engine == ENGINE ? creation.create(SALES_USER.getUsername()) : creation.create();
  }

  static long grant(final String caller, final String callee) {
    return ENGINE
        .authorization()
        .newAuthorization()
        .withPermissions(PermissionType.CALL_PROCESSES)
        .withOwnerId(caller)
        .withOwnerType(AuthorizationOwnerType.PROCESS_DEFINITION)
        .withResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
        .withResourceMatcher(AuthorizationResourceMatcher.ID)
        .withResourceId(callee)
        .create(SALES_USER.getUsername())
        .getKey();
  }

  void completeChildJob(final long childKey, final Map<String, Object> variables) {
    ENGINE
        .job()
        .ofInstance(childKey)
        .withType(helper.getJobType())
        .withVariables(variables)
        .complete(BILLING_USER.getUsername());
  }

  static Record<ProcessInstanceRecordValue> childActivated(final long parentKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withParentProcessInstanceKey(parentKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst();
  }

  static IncidentRecordValue incident(final long processInstanceKey) {
    return RecordingExporter.incidentRecords(IncidentIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .getFirst()
        .getValue();
  }

  static void assertIncident(final long processInstanceKey, final String message) {
    final var incident = incident(processInstanceKey);
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage()).isEqualTo(message);
  }

  private static String userOf(final String tenantId) {
    return (SALES.equals(tenantId) ? SALES_USER : BILLING_USER).getUsername();
  }

  private static ConfiguredUser newUser() {
    return new ConfiguredUser(
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString());
  }
}
