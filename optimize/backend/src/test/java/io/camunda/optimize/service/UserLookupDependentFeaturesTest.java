/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service;

import static io.camunda.optimize.dto.optimize.DefinitionType.PROCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.camunda.optimize.dto.optimize.IdentityDto;
import io.camunda.optimize.dto.optimize.IdentityType;
import io.camunda.optimize.dto.optimize.RoleType;
import io.camunda.optimize.dto.optimize.UserDto;
import io.camunda.optimize.dto.optimize.query.collection.CollectionRoleRequestDto;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionWithTenantIdsDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessDigestDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessDigestRequestDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessOverviewDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessUpdateDto;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.collection.CollectionRoleService;
import io.camunda.optimize.service.db.reader.CollectionReader;
import io.camunda.optimize.service.db.reader.ProcessOverviewReader;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.db.writer.CollectionWriter;
import io.camunda.optimize.service.db.writer.ProcessOverviewWriter;
import io.camunda.optimize.service.digest.DigestService;
import io.camunda.optimize.service.email.EmailService;
import io.camunda.optimize.service.exceptions.OptimizeUserOrGroupIdNotFoundException;
import io.camunda.optimize.service.exceptions.OptimizeValidationException;
import io.camunda.optimize.service.identity.AbstractIdentityService;
import io.camunda.optimize.service.onboarding.OnboardingEmailNotificationService;
import io.camunda.optimize.service.security.AuthorizedCollectionService;
import io.camunda.optimize.service.security.util.definition.DataSourceDefinitionAuthorizationService;
import io.camunda.optimize.service.util.RootUrlGenerator;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Pins what sharing, the process owner and the owner emails do today, while every user is looked up
 * through the identity service. Written before the lookup is removed, so that the change can be
 * compared against it: each test states one fact about the current behaviour.
 */
class UserLookupDependentFeaturesTest {

  private static final String REQUESTER = "ada";
  private static final String OWNER_ID = "grace";
  private static final String OWNER_NAME = "Grace Hopper";
  private static final String OWNER_EMAIL = "grace@example.com";
  private static final String PROCESS_KEY = "invoice";
  private static final String COLLECTION_ID = "sales";

  // the real class with only the lookup itself stubbed, so the checks built on it run for real
  private final AbstractIdentityService identityService =
      mock(
          AbstractIdentityService.class,
          withSettings()
              .useConstructor(
                  mock(ConfigurationService.class, org.mockito.Mockito.RETURNS_DEEP_STUBS))
              .defaultAnswer(CALLS_REAL_METHODS));
  private final EmailService emailService = mock(EmailService.class);
  private final ProcessOverviewReader processOverviewReader = mock(ProcessOverviewReader.class);
  private final DefinitionService definitionService = mock(DefinitionService.class);
  private final RootUrlGenerator rootUrlGenerator = mock(RootUrlGenerator.class);

  @BeforeEach
  void setUp() {
    when(identityService.getUserById(any())).thenReturn(Optional.empty());
    when(identityService.getGroupById(any())).thenReturn(Optional.empty());
    when(identityService.isUserAuthorizedToAccessIdentity(any(), any())).thenReturn(true);
    when(rootUrlGenerator.getRootUrl()).thenReturn("http://optimize");
  }

  private void userIsKnown(final String id, final String name, final String email) {
    when(identityService.getUserById(id))
        .thenReturn(Optional.of(new UserDto(id, name, email, List.of())));
  }

  @Nested
  class ProcessOwner {

    private final ProcessOverviewWriter processOverviewWriter = mock(ProcessOverviewWriter.class);
    private final DataSourceDefinitionAuthorizationService definitionAuthorizationService =
        mock(DataSourceDefinitionAuthorizationService.class);
    private final DigestService digestService = mock(DigestService.class);
    private final ProcessOverviewService underTest =
        new ProcessOverviewService(
            definitionService,
            definitionAuthorizationService,
            processOverviewWriter,
            processOverviewReader,
            identityService,
            mock(KpiService.class),
            digestService);

    @BeforeEach
    void processExists() {
      when(definitionService.getProcessDefinitionWithTenants(PROCESS_KEY))
          .thenReturn(
              Optional.of(
                  new DefinitionWithTenantIdsDto(
                      PROCESS_KEY, "Invoice", PROCESS, new ArrayList<>(), Set.of())));
      when(definitionAuthorizationService.isAuthorizedToAccessDefinition(
              any(), any(), any(), any()))
          .thenReturn(true);
    }

    @Test
    void shouldStoreTheUserIdOfAKnownUserAsOwner() {
      // given
      userIsKnown(OWNER_ID, OWNER_NAME, OWNER_EMAIL);
      final ProcessUpdateDto update =
          new ProcessUpdateDto(OWNER_ID, new ProcessDigestRequestDto(false));

      // when
      underTest.updateProcess(REQUESTER, PROCESS_KEY, update);

      // then
      final ArgumentCaptor<ProcessUpdateDto> stored =
          ArgumentCaptor.forClass(ProcessUpdateDto.class);
      verify(processOverviewWriter).updateProcessConfiguration(eq(PROCESS_KEY), stored.capture());
      assertThat(stored.getValue().getOwnerId()).isEqualTo(OWNER_ID);
    }

    @Test
    void shouldRefuseAnOwnerTheLookupDoesNotKnow() {
      // given
      final ProcessUpdateDto update =
          new ProcessUpdateDto("grace@example.com", new ProcessDigestRequestDto(false));

      // when / then
      assertThatThrownBy(() -> underTest.updateProcess(REQUESTER, PROCESS_KEY, update))
          .isInstanceOf(ForbiddenException.class)
          .hasMessageContaining("Could not find a user with ID grace@example.com");
      verify(processOverviewWriter, never()).updateProcessConfiguration(any(), any());
    }

    @Test
    void shouldRefuseTheRequesterAsOwnerWhenTheLookupDoesNotKnowThem() {
      // given
      final ProcessUpdateDto update =
          new ProcessUpdateDto(REQUESTER, new ProcessDigestRequestDto(false));

      // when / then
      assertThatThrownBy(() -> underTest.updateProcess(REQUESTER, PROCESS_KEY, update))
          .isInstanceOf(ForbiddenException.class);
      verify(processOverviewWriter, never()).updateProcessConfiguration(any(), any());
    }

    @Test
    void shouldAcceptAnUpdateWithoutOwner() {
      // given
      final ProcessUpdateDto update =
          new ProcessUpdateDto(null, new ProcessDigestRequestDto(false));

      // when
      underTest.updateProcess(REQUESTER, PROCESS_KEY, update);

      // then
      verify(processOverviewWriter).updateProcessConfiguration(PROCESS_KEY, update);
    }
  }

  @Nested
  class OwnerEmails {

    private final ProcessOverviewDto overview =
        new ProcessOverviewDto(
            OWNER_ID, PROCESS_KEY, new ProcessDigestDto(true, new HashMap<>()), new HashMap<>());

    @BeforeEach
    void processHasOwner() {
      when(processOverviewReader.getProcessOverviewByKey(PROCESS_KEY))
          .thenReturn(Optional.of(overview));
    }

    @Test
    void shouldSendTheOnboardingEmailToTheEmailOfTheLookedUpOwner() {
      // given
      userIsKnown(OWNER_ID, OWNER_NAME, OWNER_EMAIL);

      // when
      onboarding().sendOnboardingEmailWithErrorHandling(PROCESS_KEY);

      // then
      verify(emailService)
          .sendTemplatedEmailWithErrorHandling(eq(OWNER_EMAIL), any(), any(), any());
    }

    @Test
    void shouldSendNoOnboardingEmailWhenTheLookupDoesNotKnowTheOwner() {
      // when
      onboarding().sendOnboardingEmailWithErrorHandling(PROCESS_KEY);

      // then
      verify(emailService, never()).sendTemplatedEmailWithErrorHandling(any(), any(), any(), any());
    }

    @Test
    void shouldSendTheDigestToTheEmailOfTheLookedUpOwner() {
      // given
      userIsKnown(OWNER_ID, OWNER_NAME, OWNER_EMAIL);

      // when
      digest().handleDigestTask(PROCESS_KEY);

      // then
      verify(emailService)
          .sendTemplatedEmailWithErrorHandling(eq(OWNER_EMAIL), any(), any(), any());
    }

    @Test
    void shouldHandTheDigestToTheEmailServiceWithoutRecipientWhenTheLookupDoesNotKnowTheOwner() {
      // when
      digest().handleDigestTask(PROCESS_KEY);

      // then
      verify(emailService).sendTemplatedEmailWithErrorHandling(isNull(), any(), any(), any());
    }

    private OnboardingEmailNotificationService onboarding() {
      return new OnboardingEmailNotificationService(
          emailService,
          processOverviewReader,
          identityService,
          definitionService,
          rootUrlGenerator);
    }

    private DigestService digest() {
      final ConfigurationService configurationService = mock(ConfigurationService.class);
      when(configurationService.getNotificationEmailCompanyBranding()).thenReturn("Camunda");
      return new DigestService(
          configurationService,
          emailService,
          identityService,
          mock(KpiService.class),
          definitionService,
          mock(ProcessOverviewWriter.class),
          processOverviewReader,
          mock(ReportReader.class),
          rootUrlGenerator);
    }
  }

  @Nested
  class CollectionSharing {

    private final CollectionWriter collectionWriter = mock(CollectionWriter.class);
    private final CollectionRoleService underTest =
        new CollectionRoleService(
            mock(AuthorizedCollectionService.class),
            collectionWriter,
            mock(CollectionReader.class),
            identityService);

    @Test
    void shouldAddARoleForAUserTheLookupKnows() {
      // given
      userIsKnown(OWNER_ID, OWNER_NAME, OWNER_EMAIL);
      final List<CollectionRoleRequestDto> roles = List.of(role(OWNER_ID, IdentityType.USER));

      // when
      underTest.addRolesToCollection(REQUESTER, COLLECTION_ID, roles);

      // then
      verify(collectionWriter).addRoleToCollection(COLLECTION_ID, roles, REQUESTER);
    }

    @Test
    void shouldResolveTheTypeOfAnIdGivenWithoutType() {
      // given
      userIsKnown(OWNER_ID, OWNER_NAME, OWNER_EMAIL);
      final CollectionRoleRequestDto role = role(OWNER_ID, null);

      // when
      underTest.addRolesToCollection(REQUESTER, COLLECTION_ID, List.of(role));

      // then
      assertThat(role.getIdentity().getType()).isEqualTo(IdentityType.USER);
    }

    @Test
    void shouldRefuseAUserTheLookupDoesNotKnow() {
      // given
      final List<CollectionRoleRequestDto> roles = List.of(role("nobody", IdentityType.USER));

      // when / then
      assertThatThrownBy(() -> underTest.addRolesToCollection(REQUESTER, COLLECTION_ID, roles))
          .isInstanceOf(OptimizeValidationException.class)
          .hasMessageContaining("nobody does not exist in Optimize");
      verify(collectionWriter, never()).addRoleToCollection(any(), any(), any());
    }

    @Test
    void shouldRefuseAnUnknownIdGivenWithoutType() {
      // given
      final List<CollectionRoleRequestDto> roles = List.of(role("nobody", null));

      // when / then
      assertThatThrownBy(() -> underTest.addRolesToCollection(REQUESTER, COLLECTION_ID, roles))
          .isInstanceOf(OptimizeUserOrGroupIdNotFoundException.class);
      verify(collectionWriter, never()).addRoleToCollection(any(), any(), any());
    }

    private CollectionRoleRequestDto role(final String id, final IdentityType type) {
      return new CollectionRoleRequestDto(new IdentityDto(id, type), RoleType.VIEWER);
    }
  }
}
