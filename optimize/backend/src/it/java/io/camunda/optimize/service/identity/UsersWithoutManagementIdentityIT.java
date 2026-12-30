/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.identity;

import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static io.camunda.optimize.service.util.importing.ZeebeConstants.ZEEBE_DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.CcsmOidcTestFixture;
import io.camunda.optimize.dto.optimize.IdentityDto;
import io.camunda.optimize.dto.optimize.IdentityType;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.RoleType;
import io.camunda.optimize.dto.optimize.query.collection.CollectionRoleRequestDto;
import io.camunda.optimize.dto.optimize.query.collection.PartialCollectionDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessDigestRequestDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessUpdateDto;
import io.camunda.optimize.service.ProcessOverviewService;
import io.camunda.optimize.service.UIConfigurationService;
import io.camunda.optimize.service.alert.AlertRecipientValidator;
import io.camunda.optimize.service.alert.EnteredAlertRecipientValidator;
import io.camunda.optimize.service.collection.CollectionRoleService;
import io.camunda.optimize.service.collection.CollectionService;
import io.camunda.optimize.service.db.writer.ProcessDefinitionWriter;
import io.camunda.optimize.service.exceptions.OptimizeProcessOwnerNotAnEmailException;
import io.camunda.optimize.service.security.AuthorizedCollectionService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;

/**
 * Starts Optimize with Management Identity switched off and checks, against the real database, that
 * users are taken as entered: the services that look users up are replaced, a collection can be
 * shared with an entered id, and a process owner must be an email address.
 *
 * <p>Like {@code CslDefaultEnabledIT}, it restarts Optimize per test with its own properties.
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
public class UsersWithoutManagementIdentityIT extends AbstractIT {

  private final String ada = "ada-" + UUID.randomUUID();
  private final String grace = "grace-" + UUID.randomUUID() + "@example.com";

  @Override
  protected void startAndUseNewOptimizeInstance() {
    final Map<String, String> properties =
        new HashMap<>(CcsmOidcTestFixture.STATIC_OIDC_PROPERTIES);
    properties.put("optimize.security.csl.enabled", "true");
    properties.put(CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED, "false");
    // without Management Identity, Optimize refuses to start until someone can grant access
    properties.put("camunda.security.initialization.defaultRoles.admin.users[0]", ada);
    // and until it can tell Optimize's tokens and client tokens apart
    properties.put("camunda.security.authentication.oidc.audiences", "optimize");
    properties.put("camunda.security.authentication.oidc.client-id-claim", "client_id");
    startAndUseNewOptimizeInstance(properties, CCSM_PROFILE);
  }

  @BeforeEach
  void startWithoutManagementIdentity() {
    startAndUseNewOptimizeInstance();
  }

  @Test
  void shouldStartWithTheServicesThatDoNotLookUsersUp() {
    // then
    assertThat(embeddedOptimizeExtension.getBean(AbstractIdentityService.class))
        .isInstanceOf(EnteredIdentityService.class);
    assertThat(embeddedOptimizeExtension.getBean(AlertRecipientValidator.class))
        .isInstanceOf(EnteredAlertRecipientValidator.class);
    assertThat(
            embeddedOptimizeExtension
                .getApplicationContext()
                .getBeanNamesForType(CCSMIdentityService.class))
        .isEmpty();
  }

  @Test
  void shouldTellTheUiThatUsersCanBeEntered() {
    // when
    final boolean userSearchAvailable =
        embeddedOptimizeExtension
            .getBean(UIConfigurationService.class)
            .getUIConfiguration()
            .isUserSearchAvailable();

    // then
    assertThat(userSearchAvailable).isTrue();
  }

  @Test
  void shouldShareACollectionWithAUserWhoseIdWasEntered() {
    // given
    final String collectionId =
        embeddedOptimizeExtension
            .getBean(CollectionService.class)
            .createNewCollectionAndReturnId(
                ada, new PartialCollectionDefinitionRequestDto("sales-" + UUID.randomUUID()))
            .getId();
    final CollectionRoleService roles =
        embeddedOptimizeExtension.getBean(CollectionRoleService.class);

    // when
    roles.addRolesToCollection(
        ada,
        collectionId,
        List.of(
            new CollectionRoleRequestDto(
                new IdentityDto(grace, IdentityType.USER), RoleType.VIEWER)));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();

    // then the entered user is listed under the id that was entered, and can open the collection
    assertThat(roles.getAllRolesOfCollectionSorted(ada, collectionId))
        .extracting(role -> role.getIdentity().getId(), role -> role.getIdentity().getName())
        .contains(tuple(grace, grace));
    assertThat(
            embeddedOptimizeExtension
                .getBean(AuthorizedCollectionService.class)
                .getAuthorizedCollectionDefinitionOrFail(grace, collectionId)
                .getCurrentUserRole())
        .isEqualTo(RoleType.VIEWER);
  }

  @Test
  void shouldStoreAndShowAProcessOwnerAsEntered() {
    // given
    final String processKey = importProcess();
    final ProcessOverviewService processOverview =
        embeddedOptimizeExtension.getBean(ProcessOverviewService.class);

    // when
    processOverview.updateProcess(
        ada, processKey, new ProcessUpdateDto(grace, new ProcessDigestRequestDto(false)));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();

    // then
    assertThat(processOverview.getAllProcessOverviews(null))
        .filteredOn(overview -> processKey.equals(overview.getProcessDefinitionKey()))
        .singleElement()
        .satisfies(
            overview -> {
              assertThat(overview.getOwner().getId()).isEqualTo(grace);
              assertThat(overview.getOwner().getName()).isEqualTo(grace);
            });
  }

  @Test
  void shouldRejectAProcessOwnerThatIsNoEmailAddress() {
    // given
    final String processKey = importProcess();

    // when
    final Throwable thrown =
        catchThrowable(
            () ->
                embeddedOptimizeExtension
                    .getBean(ProcessOverviewService.class)
                    .updateProcess(
                        ada,
                        processKey,
                        new ProcessUpdateDto("grace", new ProcessDigestRequestDto(false))));

    // then
    assertThat(thrown).isInstanceOf(OptimizeProcessOwnerNotAnEmailException.class);
  }

  private String importProcess() {
    final String processKey = "invoice-" + UUID.randomUUID();
    embeddedOptimizeExtension
        .getBean(ProcessDefinitionWriter.class)
        .importProcessDefinitions(
            List.of(
                ProcessDefinitionOptimizeDto.builder()
                    .id(processKey + ":1")
                    .key(processKey)
                    .version("1")
                    .name(processKey)
                    .tenantId(ZEEBE_DEFAULT_TENANT_ID)
                    .bpmn20Xml("<definitions/>")
                    .build()));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
    return processKey;
  }
}
