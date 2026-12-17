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
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.identity.sdk.Identity;
import io.camunda.optimize.dto.optimize.IdentityDto;
import io.camunda.optimize.dto.optimize.IdentityType;
import io.camunda.optimize.dto.optimize.RoleType;
import io.camunda.optimize.dto.optimize.query.alert.AlertCreationRequestDto;
import io.camunda.optimize.dto.optimize.query.alert.AlertDefinitionDto;
import io.camunda.optimize.dto.optimize.query.alert.AlertInterval;
import io.camunda.optimize.dto.optimize.query.alert.AlertIntervalUnit;
import io.camunda.optimize.dto.optimize.query.alert.AlertThresholdOperator;
import io.camunda.optimize.dto.optimize.query.collection.CollectionDataDto;
import io.camunda.optimize.dto.optimize.query.collection.CollectionDefinitionDto;
import io.camunda.optimize.dto.optimize.query.collection.CollectionRoleRequestDto;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionWithTenantIdsDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessDigestDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessDigestRequestDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessOverviewDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessOverviewResponseDto;
import io.camunda.optimize.dto.optimize.query.processoverview.ProcessUpdateDto;
import io.camunda.optimize.dto.optimize.query.report.SingleReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.single.ViewProperty;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewDto;
import io.camunda.optimize.dto.optimize.query.ui_configuration.UIConfigurationResponseDto;
import io.camunda.optimize.license.LicenseType;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.alert.AlertCheckJobFactory;
import io.camunda.optimize.service.alert.AlertEmailNotificationService;
import io.camunda.optimize.service.alert.AlertJob;
import io.camunda.optimize.service.alert.AlertRecipientValidator;
import io.camunda.optimize.service.alert.AlertReminderJobFactory;
import io.camunda.optimize.service.alert.AlertService;
import io.camunda.optimize.service.alert.CCSMAlertRecipientValidator;
import io.camunda.optimize.service.alert.EnteredAlertRecipientValidator;
import io.camunda.optimize.service.collection.CollectionRoleService;
import io.camunda.optimize.service.db.reader.AlertReader;
import io.camunda.optimize.service.db.reader.CollectionReader;
import io.camunda.optimize.service.db.reader.ProcessOverviewReader;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.db.report.PlainReportEvaluationHandler;
import io.camunda.optimize.service.db.writer.AlertWriter;
import io.camunda.optimize.service.db.writer.CollectionWriter;
import io.camunda.optimize.service.db.writer.ProcessOverviewWriter;
import io.camunda.optimize.service.digest.DigestService;
import io.camunda.optimize.service.email.EmailService;
import io.camunda.optimize.service.identity.AbstractIdentityService;
import io.camunda.optimize.service.identity.CCSMIdentityService;
import io.camunda.optimize.service.identity.CCSMUserCache;
import io.camunda.optimize.service.identity.EnteredIdentityService;
import io.camunda.optimize.service.metadata.OptimizeVersionService;
import io.camunda.optimize.service.onboarding.OnboardingEmailNotificationService;
import io.camunda.optimize.service.report.ReportService;
import io.camunda.optimize.service.security.AuthorizedCollectionService;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.util.definition.DataSourceDefinitionAuthorizationService;
import io.camunda.optimize.service.tenant.TenantService;
import io.camunda.optimize.service.util.RootUrlGenerator;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.mockito.ArgumentCaptor;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

/**
 * Sharing, alerts, the process owner and the owner emails with Management Identity switched off:
 * Optimize takes the user id or email address as it was typed and looks nobody up. One test per
 * scenario of ticket #72056; {@link UserLookupDependentFeaturesTest} holds what the same features
 * do while Management Identity is on.
 */
class UserFeaturesWithoutManagementIdentityTest {

  private static final String ADA = "ada";
  private static final String OWNER_EMAIL = "grace@example.com";
  private static final String OWNER_STORED_AS_ID = "33129f55-907c";
  private static final String RECIPIENT = "ops@example.com";
  private static final String PROCESS_KEY = "invoice";
  private static final String COLLECTION_ID = "sales";
  private static final String REPORT_ID = "open-invoices";

  private final ConfigurationService configurationService =
      mock(ConfigurationService.class, RETURNS_DEEP_STUBS);
  private final CCSMTokenService tokenService = mock(CCSMTokenService.class);
  private final EmailService emailService = mock(EmailService.class);
  private final ProcessOverviewReader processOverviewReader = mock(ProcessOverviewReader.class);
  private final ProcessOverviewWriter processOverviewWriter = mock(ProcessOverviewWriter.class);
  private final DefinitionService definitionService = mock(DefinitionService.class);
  private final DataSourceDefinitionAuthorizationService definitionAuthorizationService =
      mock(DataSourceDefinitionAuthorizationService.class);
  private final RootUrlGenerator rootUrlGenerator = mock(RootUrlGenerator.class);
  private final CollectionWriter collectionWriter = mock(CollectionWriter.class);
  private final CollectionReader collectionReader = mock(CollectionReader.class);
  private final AlertWriter alertWriter = mock(AlertWriter.class);
  private final ReportService reportService = mock(ReportService.class, RETURNS_DEEP_STUBS);

  @BeforeEach
  void setUp() {
    when(rootUrlGenerator.getRootUrl()).thenReturn("http://optimize");
    when(configurationService.getNotificationEmailCompanyBranding()).thenReturn("Camunda");
    when(configurationService.getEntityConfiguration().getNameMaxLength()).thenReturn(100);
    when(definitionService.getProcessDefinitionWithTenants(PROCESS_KEY))
        .thenReturn(
            Optional.of(
                new DefinitionWithTenantIdsDto(
                    PROCESS_KEY, "Invoice", PROCESS, new ArrayList<>(), Set.of())));
    when(definitionAuthorizationService.isAuthorizedToAccessDefinition(any(), any(), any(), any()))
        .thenReturn(true);
    when(reportService.getReportDefinition(REPORT_ID, ADA).getDefinitionDto()).thenReturn(report());
    when(alertWriter.createAlert(any()))
        .thenAnswer(
            invocation -> {
              final AlertDefinitionDto alert = invocation.getArgument(0);
              alert.setId("alert-1");
              return alert;
            });
  }

  @ParameterizedTest
  @NullSource
  @EnumSource(value = IdentityType.class, names = "USER")
  @Tag("scenario-72056-1")
  void shouldShareACollectionWithATypedInUserId(final IdentityType type) {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    final List<CollectionRoleRequestDto> roles =
        List.of(new CollectionRoleRequestDto(new IdentityDto("grace", type), RoleType.VIEWER));

    // when
    collectionRoles(identityService).addRolesToCollection(ADA, COLLECTION_ID, roles);

    // then
    verify(collectionWriter).addRoleToCollection(COLLECTION_ID, roles, ADA);
    assertThat(roles.get(0).getIdentity()).isEqualTo(new IdentityDto("grace", IdentityType.USER));
  }

  @Test
  @Tag("scenario-72056-2")
  void shouldStoreAnAlertWithATypedInRecipient() {
    // given
    final AlertService alertService = alertService(new EnteredAlertRecipientValidator());

    // when
    alertService.createAlert(alertFor(RECIPIENT), ADA);

    // then
    final ArgumentCaptor<AlertDefinitionDto> stored =
        ArgumentCaptor.forClass(AlertDefinitionDto.class);
    verify(alertWriter).createAlert(stored.capture());
    assertThat(stored.getValue().getEmails()).containsExactly(RECIPIENT);
  }

  @Test
  @Tag("scenario-72056-3")
  void shouldEmailTheTypedInRecipientWhenTheAlertTriggers() {
    // given an alert with threshold 10 that was created with a typed-in recipient
    alertService(new EnteredAlertRecipientValidator()).createAlert(alertFor(RECIPIENT), ADA);
    final ArgumentCaptor<AlertDefinitionDto> stored =
        ArgumentCaptor.forClass(AlertDefinitionDto.class);
    verify(alertWriter).createAlert(stored.capture());

    // when the report evaluates to 12
    alertJob(stored.getValue(), 12.0).execute(jobContextFor(stored.getValue()));

    // then
    verify(emailService).sendEmailWithErrorHandling(eq(RECIPIENT), any(), any());
  }

  @Test
  @Tag("scenario-72056-4")
  void shouldSetATypedInEmailAsProcessOwner() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    final ProcessOverviewService processOverview = processOverview(identityService);

    // when
    processOverview.updateProcess(ADA, PROCESS_KEY, ownerUpdate(OWNER_EMAIL));

    // then
    assertThat(storedOwner()).isEqualTo(OWNER_EMAIL);
    assertThat(shownOwner(processOverview, OWNER_EMAIL)).isEqualTo(OWNER_EMAIL);
  }

  @Test
  @Tag("scenario-72056-5")
  void shouldLetAUserSetThemselfAsProcessOwner() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    final ProcessOverviewService processOverview = processOverview(identityService);

    // when
    processOverview.updateProcess(ADA, PROCESS_KEY, ownerUpdate(ADA));

    // then
    assertThat(storedOwner()).isEqualTo(ADA);
    assertThat(shownOwner(processOverview, ADA)).isEqualTo(ADA);
  }

  @Test
  @Tag("scenario-72056-6")
  void shouldSendTheDigestToTheOwnersEmail() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    processHasOwner(OWNER_EMAIL);

    // when
    digest(identityService).handleDigestTask(PROCESS_KEY);

    // then
    verify(emailService).sendTemplatedEmailWithErrorHandling(eq(OWNER_EMAIL), any(), any(), any());
  }

  @Test
  @Tag("scenario-72056-7")
  void shouldSendTheOnboardingEmailToTheOwnersEmail() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    processHasOwner(OWNER_EMAIL);

    // when
    onboarding(identityService).sendOnboardingEmailWithErrorHandling(PROCESS_KEY);

    // then
    verify(emailService).sendTemplatedEmailWithErrorHandling(eq(OWNER_EMAIL), any(), any(), any());
  }

  @Test
  @Tag("scenario-72056-8")
  void shouldTellTheUiThatOwnersAndAlertsAreAvailable() {
    // given Management Identity is switched off and its user search is not available
    final MockEnvironment environment = environmentWithManagementIdentityOff();
    assertThat(CslAccessStoreCondition.isActive(environment)).isTrue();
    final Identity identity = mock(Identity.class);
    final CamundaLicenseService licenseService = mock(CamundaLicenseService.class);
    when(licenseService.getCamundaLicenseType()).thenReturn(LicenseType.SAAS);

    // when
    final UIConfigurationResponseDto uiConfiguration =
        new UIConfigurationService(
                configurationService,
                mock(OptimizeVersionService.class),
                mock(TenantService.class),
                mock(SettingsService.class, RETURNS_DEEP_STUBS),
                licenseService,
                environment,
                Optional.empty(),
                identity)
            .getUIConfiguration();

    // then
    assertThat(uiConfiguration.isUserSearchAvailable()).isTrue();
    verifyNoInteractions(identity);
  }

  @Test
  @Tag("scenario-72056-9")
  void shouldNotLookUpAnyUserInManagementIdentity() {
    // given an Optimize that starts with Management Identity switched off, while the client for
    // Management Identity and the user cache built on it still exist
    final Identity identity = mock(Identity.class);
    new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("ccsm"))
        .withPropertyValues(CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED + "=false")
        .withBean(ConfigurationService.class, () -> configurationService)
        .withBean(CCSMTokenService.class, () -> tokenService)
        .withBean(Identity.class, () -> identity)
        .withUserConfiguration(
            CCSMUserCache.class,
            CCSMIdentityService.class,
            EnteredIdentityService.class,
            CCSMAlertRecipientValidator.class,
            EnteredAlertRecipientValidator.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(CCSMUserCache.class);
              final AbstractIdentityService identityService =
                  context.getBean(AbstractIdentityService.class);
              final AlertRecipientValidator recipientValidator =
                  context.getBean(AlertRecipientValidator.class);

              // when the features that used to look users up are used
              collectionRoles(identityService)
                  .addRolesToCollection(
                      ADA,
                      COLLECTION_ID,
                      List.of(
                          new CollectionRoleRequestDto(
                              new IdentityDto("grace", IdentityType.USER), RoleType.VIEWER)));
              alertService(recipientValidator).createAlert(alertFor(RECIPIENT), ADA);
              processOverview(identityService)
                  .updateProcess(ADA, PROCESS_KEY, ownerUpdate(OWNER_EMAIL));

              // then they work without a single call to Management Identity
              assertThat(storedOwner()).isEqualTo(OWNER_EMAIL);
              verifyNoInteractions(identity);
              verifyNoInteractions(tokenService);
            });
  }

  @Test
  @Tag("scenario-72056-10")
  void shouldRefuseAnOwnerFromAUserWithoutAccessToTheProcess() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    when(definitionAuthorizationService.isAuthorizedToAccessDefinition(any(), any(), any(), any()))
        .thenReturn(false);

    // when / then
    assertThatThrownBy(
            () ->
                processOverview(identityService)
                    .updateProcess(ADA, PROCESS_KEY, ownerUpdate(OWNER_EMAIL)))
        .isInstanceOf(ForbiddenException.class);
    verify(processOverviewWriter, never()).updateProcessConfiguration(any(), any());
  }

  @Test
  @Tag("scenario-72056-11")
  void shouldGiveTheUserWhoseIdWasTypedInAccessToTheCollection() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    final List<CollectionRoleRequestDto> roles =
        List.of(
            new CollectionRoleRequestDto(
                new IdentityDto("7f3c-grace", IdentityType.USER), RoleType.VIEWER));
    collectionRoles(identityService).addRolesToCollection(ADA, COLLECTION_ID, roles);
    collectionIsStoredWith(roles);

    // when
    final Optional<RoleType> role =
        new AuthorizedCollectionService(collectionReader, identityService)
            .getUsersCollectionResourceRole("7f3c-grace", COLLECTION_ID);

    // then
    assertThat(role).contains(RoleType.VIEWER);
  }

  @Test
  @Tag("scenario-72056-12")
  void shouldShowAnOwnerStoredAsUserIdAsThatId() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);

    // when / then
    assertThat(shownOwner(processOverview(identityService), OWNER_STORED_AS_ID))
        .isEqualTo(OWNER_STORED_AS_ID);
  }

  @Test
  @Tag("scenario-72056-13")
  void shouldSendNoEmailForAnOwnerThatIsNotAnEmailAddress() {
    // given
    final AbstractIdentityService identityService =
        new EnteredIdentityService(configurationService, tokenService);
    processHasOwner(OWNER_STORED_AS_ID);

    // when
    digest(identityService).handleDigestTask(PROCESS_KEY);
    onboarding(identityService).sendOnboardingEmailWithErrorHandling(PROCESS_KEY);

    // then
    verifyNoInteractions(emailService);
  }

  private static MockEnvironment environmentWithManagementIdentityOff() {
    final MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles("ccsm");
    environment.setProperty(CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED, "false");
    return environment;
  }

  private CollectionRoleService collectionRoles(final AbstractIdentityService identityService) {
    return new CollectionRoleService(
        mock(AuthorizedCollectionService.class),
        collectionWriter,
        collectionReader,
        identityService);
  }

  private void collectionIsStoredWith(final List<CollectionRoleRequestDto> roles) {
    final CollectionDataDto data = new CollectionDataDto();
    data.setRoles(
        roles.stream()
            .map(role -> new CollectionRoleRequestDto(role.getIdentity(), role.getRole()))
            .toList());
    final CollectionDefinitionDto collection = new CollectionDefinitionDto();
    collection.setId(COLLECTION_ID);
    collection.setData(data);
    when(collectionReader.getCollection(COLLECTION_ID)).thenReturn(Optional.of(collection));
  }

  private ProcessOverviewService processOverview(final AbstractIdentityService identityService) {
    return new ProcessOverviewService(
        definitionService,
        definitionAuthorizationService,
        processOverviewWriter,
        processOverviewReader,
        identityService,
        mock(KpiService.class),
        mock(DigestService.class));
  }

  private static ProcessUpdateDto ownerUpdate(final String ownerId) {
    return new ProcessUpdateDto(ownerId, new ProcessDigestRequestDto(false));
  }

  private String storedOwner() {
    final ArgumentCaptor<ProcessUpdateDto> stored = ArgumentCaptor.forClass(ProcessUpdateDto.class);
    verify(processOverviewWriter).updateProcessConfiguration(eq(PROCESS_KEY), stored.capture());
    return stored.getValue().getOwnerId();
  }

  /** The owner name the process overview shows for a process stored with this owner. */
  private String shownOwner(final ProcessOverviewService processOverview, final String owner) {
    when(definitionService.getAllDefinitionsWithTenants(PROCESS))
        .thenReturn(
            List.of(
                new DefinitionWithTenantIdsDto(
                    PROCESS_KEY, "Invoice", PROCESS, new ArrayList<>(), Set.of())));
    when(processOverviewReader.getProcessOverviewsByKey(any()))
        .thenReturn(Map.of(PROCESS_KEY, overviewWithOwner(owner)));
    return processOverview.getAllProcessOverviews(ADA, null).stream()
        .map(ProcessOverviewResponseDto::getOwner)
        .map(shown -> shown.getName())
        .findFirst()
        .orElseThrow();
  }

  private void processHasOwner(final String owner) {
    when(processOverviewReader.getProcessOverviewByKey(PROCESS_KEY))
        .thenReturn(Optional.of(overviewWithOwner(owner)));
  }

  private static ProcessOverviewDto overviewWithOwner(final String owner) {
    return new ProcessOverviewDto(
        owner, PROCESS_KEY, new ProcessDigestDto(true, new HashMap<>()), new HashMap<>());
  }

  private OnboardingEmailNotificationService onboarding(
      final AbstractIdentityService identityService) {
    return new OnboardingEmailNotificationService(
        emailService, processOverviewReader, identityService, definitionService, rootUrlGenerator);
  }

  private DigestService digest(final AbstractIdentityService identityService) {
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

  private AlertService alertService(final AlertRecipientValidator recipientValidator) {
    return new AlertService(
        mock(ApplicationContext.class),
        mock(AlertReader.class),
        alertWriter,
        configurationService,
        mock(AlertReminderJobFactory.class),
        mock(AlertCheckJobFactory.class),
        reportService,
        mock(AuthorizedCollectionService.class),
        recipientValidator);
  }

  private static SingleProcessReportDefinitionRequestDto report() {
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto();
    report.setId(REPORT_ID);
    report.setName("Open invoices");
    report.setCollectionId(COLLECTION_ID);
    report.getData().setView(new ProcessViewDto(ViewProperty.FREQUENCY));
    return report;
  }

  private static AlertCreationRequestDto alertFor(final String recipient) {
    final AlertCreationRequestDto alert = new AlertCreationRequestDto();
    alert.setName("Too many open invoices");
    alert.setReportId(REPORT_ID);
    alert.setThreshold(10.0);
    alert.setThresholdOperator(AlertThresholdOperator.GREATER);
    alert.setCheckInterval(new AlertInterval(10, AlertIntervalUnit.MINUTES));
    alert.setEmails(List.of(recipient));
    return alert;
  }

  @SuppressWarnings("unchecked")
  private AlertJob alertJob(final AlertDefinitionDto alert, final double reportValue) {
    final AlertReader alertReader = mock(AlertReader.class);
    when(alertReader.getAlert(alert.getId())).thenReturn(Optional.of(alert));
    final ReportReader reportReader = mock(ReportReader.class);
    when(reportReader.getReport(REPORT_ID)).thenReturn(Optional.of(report()));
    final SingleReportEvaluationResult<Double> result =
        mock(SingleReportEvaluationResult.class, RETURNS_DEEP_STUBS);
    when(result.getFirstCommandResult().getFirstMeasureData()).thenReturn(reportValue);
    final PlainReportEvaluationHandler reportEvaluator =
        mock(PlainReportEvaluationHandler.class, RETURNS_DEEP_STUBS);
    when(reportEvaluator.evaluateReport(any()).getEvaluationResult())
        .thenReturn((SingleReportEvaluationResult) result);
    return new AlertJob(
        configurationService,
        List.of(new AlertEmailNotificationService(configurationService, emailService)),
        alertReader,
        reportReader,
        alertWriter,
        reportEvaluator);
  }

  private static JobExecutionContext jobContextFor(final AlertDefinitionDto alert) {
    final JobDetail jobDetail = mock(JobDetail.class, RETURNS_DEEP_STUBS);
    when(jobDetail.getJobDataMap().getString("alertId")).thenReturn(alert.getId());
    when(jobDetail.getKey()).thenReturn(new JobKey("check-" + alert.getId()));
    final JobExecutionContext context = mock(JobExecutionContext.class);
    when(context.getJobDetail()).thenReturn(jobDetail);
    return context;
  }
}
