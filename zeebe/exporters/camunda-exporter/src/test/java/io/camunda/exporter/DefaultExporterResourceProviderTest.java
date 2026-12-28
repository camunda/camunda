/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter;

import static io.camunda.exporter.DefaultExporterResourceProvider.PROCESS_DEFINITION_PARTITION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.camunda.exporter.cache.ExporterEntityCacheProvider;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.errorhandling.Error;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.ExportHandler;
import io.camunda.exporter.handlers.ProcessCreatedHandler;
import io.camunda.exporter.handlers.ProcessFullyDeletedHandler;
import io.camunda.exporter.handlers.ProcessStateHandler;
import io.camunda.exporter.handlers.VariableHandler;
import io.camunda.exporter.handlers.VariableHistoryHandler;
import io.camunda.exporter.handlers.auditlog.AuditLogCleanupHandler;
import io.camunda.exporter.handlers.auditlog.AuditLogHandler;
import io.camunda.exporter.handlers.batchoperation.BatchOperationChunkCreatedItemHandler;
import io.camunda.exporter.handlers.waitstate.WaitStateAddHandler;
import io.camunda.exporter.handlers.waitstate.WaitStateRemoveHandler;
import io.camunda.exporter.handlers.waitstate.WaitStateUpdateHandler;
import io.camunda.search.test.utils.TestObjectMapper;
import io.camunda.webapps.schema.descriptors.ComponentNames;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.index.ProcessIndex;
import io.camunda.webapps.schema.descriptors.template.BatchOperationTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableHistoryTemplate;
import io.camunda.webapps.schema.descriptors.template.WaitStateTemplate;
import io.camunda.zeebe.exporter.common.auditlog.transformers.AuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.AuditLogTransformerRegistry;
import io.camunda.zeebe.exporter.common.waitstate.transformers.WaitStateTransformerRegistry;
import io.camunda.zeebe.exporter.test.ExporterTestContext;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.ValueTypeMapping;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

public class DefaultExporterResourceProviderTest {

  /**
   * Cache for reverse lookup: RecordValue class -> ValueType. Built once from {@link
   * ValueTypeMapping} to avoid repeated iteration.
   */
  private static final Map<Class<? extends RecordValue>, ValueType> RECORD_VALUE_TO_VALUE_TYPE =
      buildRecordValueToValueTypeMap();

  @ParameterizedTest
  @MethodSource("configProvider")
  void shouldHaveCorrectFullQualifiedNamesForIndexAndTemplates(final ExporterConfiguration config) {
    final var provider = new DefaultExporterResourceProvider();

    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    provider
        .getIndexDescriptors()
        .forEach(
            descriptor -> {
              final var name = descriptor.getFullQualifiedName();
              assertThat(name.matches(descriptor.getAllVersionsIndexNameRegexPattern())).isTrue();
              assertThat(
                      isValidIndexDescriptorName(descriptor, config.getConnect().getIndexPrefix()))
                  .isTrue();
            });

    provider
        .getIndexTemplateDescriptors()
        .forEach(
            descriptor ->
                assertThat(
                        isValidIndexTemplateDescriptorName(
                            descriptor, config.getConnect().getIndexPrefix()))
                    .isTrue());
  }

  @Test
  void shouldExportPendingBatchOperationItemsWhenConfigIsTrue() {
    // given
    final var config = new ExporterConfiguration();
    config.getBatchOperation().setExportItemsOnCreation(true);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then
    assertThat(
            provider.getExportHandlers().stream()
                .filter(BatchOperationChunkCreatedItemHandler.class::isInstance)
                .toList())
        .hasSize(1);
  }

  @Test
  void shouldNotExportPendingBatchOperationItemsWhenConfigIsFalse() {
    // given
    final var config = new ExporterConfiguration();
    config.getBatchOperation().setExportItemsOnCreation(false);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then
    assertThat(
            provider.getExportHandlers().stream()
                .filter(BatchOperationChunkCreatedItemHandler.class::isInstance)
                .toList())
        .isEmpty();
  }

  @Test
  void shouldNotAddSameHandlerMultipleTimes() {
    // given
    final var config = new ExporterConfiguration();
    config.getBatchOperation().setExportItemsOnCreation(true);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then
    // AuditLogHandlers and WaitState handlers are excluded because they by design have multiple
    // instances (one per transformer)
    final var handlersExcludingMultiInstance =
        provider.getExportHandlers().stream()
            .filter(handler -> !(handler instanceof AuditLogHandler))
            .filter(handler -> !(handler instanceof AuditLogCleanupHandler))
            .filter(handler -> !(handler instanceof WaitStateAddHandler))
            .filter(handler -> !(handler instanceof WaitStateUpdateHandler))
            .filter(handler -> !(handler instanceof WaitStateRemoveHandler))
            .toList();

    assertThat(handlersExcludingMultiInstance)
        .hasSize(
            (int)
                handlersExcludingMultiInstance.stream()
                    .map(ExportHandler::getClass)
                    .distinct()
                    .count());
  }

  @Test
  void shouldAddWaitStateHandlersFromAddWaitStateHandlersMethod() {
    // given
    final var config = new ExporterConfiguration();
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // when
    final var waitStateAddHandlers =
        provider.getExportHandlers().stream()
            .filter(WaitStateAddHandler.class::isInstance)
            .map(h -> (WaitStateAddHandler<?>) h)
            .toList();

    // then — one WaitStateAddHandler per registered transformer, each with the correct ValueType
    final Map<String, ValueType> expectedTransformers =
        WaitStateTransformerRegistry.createAllTransformers().stream()
            .collect(
                Collectors.toMap(
                    t -> t.getClass().getName(), transformer -> transformer.config().valueType()));

    assertThat(
            waitStateAddHandlers.stream()
                .collect(
                    Collectors.toMap(
                        h -> h.getTransformer().getClass().getName(),
                        ExportHandler::getHandledValueType)))
        .containsExactlyInAnyOrderEntriesOf(expectedTransformers);

    assertThat(waitStateAddHandlers)
        .as(
            "Should have exactly "
                + expectedTransformers.size()
                + " WaitStateAddHandler instances added by addWaitStateHandlers method")
        .hasSize(expectedTransformers.size());
  }

  @Test
  void shouldNotAddWaitStateHandlersWhenDisabled() {
    // given
    final var config = new ExporterConfiguration();
    config.getWaitState().setEnabled(false);

    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // when / then
    assertThat(
            provider.getExportHandlers().stream()
                .filter(WaitStateAddHandler.class::isInstance)
                .toList())
        .as("No WaitStateAddHandler should be registered when waitState is disabled")
        .isEmpty();
    assertThat(
            provider.getExportHandlers().stream()
                .filter(WaitStateRemoveHandler.class::isInstance)
                .toList())
        .as("No WaitStateRemoveHandler should be registered when waitState is disabled")
        .isEmpty();
  }

  @ParameterizedTest
  @MethodSource("expectedAuditLogTransformers")
  void shouldAddAuditLogHandlersFromAddAuditLogHandlersMethod(
      final int partitionId, final Map<Class<?>, ValueType> expectedTransformers) {
    // given
    final var config = new ExporterConfiguration();
    final var context = new ExporterTestContext();
    context.setPartitionId(partitionId);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        context,
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then
    final var auditLogHandlers =
        provider.getExportHandlers().stream().filter(AuditLogHandler.class::isInstance).toList();

    // Verify that all expected AuditLogHandler transformers are present
    assertThat(
            auditLogHandlers.stream()
                .collect(
                    Collectors.toMap(
                        exportHandler ->
                            (Class)
                                ((AuditLogHandler<?>) exportHandler).getTransformer().getClass(),
                        ExportHandler::getHandledValueType)))
        .containsExactlyInAnyOrderEntriesOf(expectedTransformers);

    assertThat(auditLogHandlers)
        .as(
            "Should have exactly "
                + expectedTransformers.size()
                + " AuditLogHandler instances added by addAuditLogHandlers method")
        .hasSize(expectedTransformers.size());
  }

  @Test
  void shouldNotRegisterTheVariableHistoryHandlerWhenItsSwitchIsOff() {
    // given the audit log is on, and the history switch is off
    final var config = new ExporterConfiguration();
    config.getAuditLog().setVariableHistoryEnabled(false);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(PROCESS_DEFINITION_PARTITION),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then the audit log keeps its handlers, and the history has none
    final var handlers = provider.getExportHandlers();
    assertThat(handlers).noneMatch(VariableHistoryHandler.class::isInstance);
    assertThat(handlers).anyMatch(AuditLogHandler.class::isInstance);
  }

  @ParameterizedTest
  @ValueSource(ints = {PROCESS_DEFINITION_PARTITION, 2})
  void shouldRegisterTheVariableHistoryHandlerWhenItsSwitchIsOn(final int partitionId) {
    // given
    final var config = new ExporterConfiguration();
    config.getAuditLog().setVariableHistoryEnabled(true);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(partitionId),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then the variable handler stays, and the history handler writes to its own index
    final var handlers = provider.getExportHandlers();
    assertThat(handlers).filteredOn(VariableHistoryHandler.class::isInstance).hasSize(1);
    assertThat(handlers).anyMatch(VariableHandler.class::isInstance);
    assertThat(handlers)
        .filteredOn(VariableHistoryHandler.class::isInstance)
        .extracting(ExportHandler::getIndexName)
        .containsExactly(new VariableHistoryTemplate("", true).getFullQualifiedName());
  }

  @Test
  void shouldNotRegisterTheVariableHistoryHandlerWhenTheAuditLogIsDisabled() {
    // given the history switch is on, but the audit log is off
    final var config = new ExporterConfiguration();
    config.getAuditLog().setVariableHistoryEnabled(true);
    config.getAuditLog().setEnabled(false);

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(PROCESS_DEFINITION_PARTITION),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // then
    assertThat(provider.getExportHandlers()).noneMatch(VariableHistoryHandler.class::isInstance);
  }

  /**
   * Verifies that all `ExportHandlers` declare a `ValueType` in `getHandledValueType()` that
   * matches their `RecordValue` type parameter according to `ValueTypeMapping`.
   *
   * @see ValueTypeMapping for the correct mapping between `RecordValue` types and `ValueTypes`.
   */
  @Test
  void shouldHaveAllHandlersWithCorrectValueTypeMatchingRecordValueTypeParameter() {
    // given
    final var config = new ExporterConfiguration();
    // enable audit log, variable history and batch operation export to include their handlers
    config.getAuditLog().setEnabled(true);
    config.getAuditLog().setVariableHistoryEnabled(true);
    config.getBatchOperation().setExportItemsOnCreation(true);

    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(PROCESS_DEFINITION_PARTITION),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // when
    final var handlers = provider.getExportHandlers();

    // then
    assertSoftly(
        softly -> {
          for (final var handler : handlers) {
            final var handlerName = handler.getClass().getSimpleName();
            final var recordValueType = retrieveRecordValueTypeParameterFrom(handler);

            softly
                .assertThat(recordValueType)
                .as(
                    """
                    Handler '%s' could not determine RecordValue type parameter.

                    Ensure the handler properly implements 'ExportHandler<T, R extends RecordValue>'
                    with a concrete RecordValue type.""",
                    handlerName)
                .isNotNull();

            if (recordValueType == null) {
              continue;
            }

            final var expectedValueType = getExpectedValueType(recordValueType);
            softly
                .assertThat(expectedValueType)
                .as(
                    """
                    Handler '%s' uses RecordValue type '%s' which has no mapping in ValueTypeMapping.

                    This could indicate:
                      - A missing mapping in ValueTypeMapping.java for this RecordValue type
                      - The handler is using an invalid RecordValue type

                    See ValueTypeMapping.java for valid RecordValue to ValueType mappings.""",
                    handlerName, recordValueType.getSimpleName())
                .isNotNull();

            if (expectedValueType == null) {
              continue;
            }

            final var actualValueType = handler.getHandledValueType();
            softly
                .assertThat(actualValueType)
                .as(
                    """
                    Handler '%s' has mismatched ValueType configuration:
                      - RecordValue type parameter: %s
                      - Declared getHandledValueType(): %s
                      - Expected ValueType: %s

                    Fix: Change '%s#getHandledValueType()' to return 'ValueType.%s'
                    See ValueTypeMapping.java for the correct mapping between RecordValue types and ValueTypes.""",
                    handlerName,
                    recordValueType.getSimpleName(),
                    actualValueType,
                    expectedValueType,
                    handlerName,
                    expectedValueType.name())
                .isEqualTo(expectedValueType);
          }
        });
  }

  @Test
  void shouldRegisterProcessCreatedStateAndDeletionHandlersOnDeploymentPartition() {
    // given
    final var config = new ExporterConfiguration();
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(PROCESS_DEFINITION_PARTITION),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // when
    final var handlers = provider.getExportHandlers();

    // then
    assertThat(handlers).anyMatch(ProcessCreatedHandler.class::isInstance);
    assertThat(handlers).anyMatch(ProcessStateHandler.class::isInstance);
    assertThat(handlers).anyMatch(ProcessFullyDeletedHandler.class::isInstance);
    assertThat(handlers)
        .filteredOn(
            handler ->
                !(handler instanceof AuditLogHandler || handler instanceof AuditLogCleanupHandler))
        .extracting(ExportHandler::getHandledValueType)
        .doesNotContain(ValueType.PROCESS_DEFINITION_SUSPENSION);
  }

  @Test
  void shouldNotRegisterProcessStateOrDeletionHandlersOnNonDeploymentPartition() {
    // given
    final var config = new ExporterConfiguration();
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(PROCESS_DEFINITION_PARTITION + 1),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // when
    final var handlers = provider.getExportHandlers();

    // then
    assertThat(handlers).anyMatch(ProcessCreatedHandler.class::isInstance);
    assertThat(handlers).noneMatch(ProcessStateHandler.class::isInstance);
    assertThat(handlers).noneMatch(ProcessFullyDeletedHandler.class::isInstance);
  }

  @Test
  void shouldNotIgnoreErrorsByDefault() {
    final var handlers = getCustomErrorHandlers();
    assertThatThrownBy(
            () -> handlers.accept("some-index", new Error("Simulated error", "problem", 404)))
        .isInstanceOf(PersistenceException.class)
        .hasMessageContaining("Simulated error");
  }

  @ParameterizedTest
  @ValueSource(strings = {"operate-operation-8.4.1_", "operate-list-view-8.3.0_"})
  void shouldIgnoreDocumentDoesNotExistForAppropriateIndexes(final String index) {
    final var handlers = getCustomErrorHandlers();
    handlers.accept(
        index,
        new io.camunda.exporter.errorhandling.Error(
            "Simulated error", "document_missing_exception", 500));
    handlers.accept(index, new Error("Simulated error", "problem", 404));
  }

  @ParameterizedTest
  @ValueSource(strings = {"operate-operation-8.4.1_ord00001", "operate-list-view-8.3.0_ord12345"})
  void shouldIgnoreDocumentDoesNotExistForAppropriateOrdinalIndexes(final String index) {
    final var handlers = getCustomErrorHandlers();
    handlers.accept(
        index,
        new io.camunda.exporter.errorhandling.Error(
            "Simulated error", "document_missing_exception", 500));
    handlers.accept(index, new Error("Simulated error", "problem", 404));
  }

  private static BiConsumer<String, Error> getCustomErrorHandlers() {
    final var config = new ExporterConfiguration();

    // when
    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext(),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    final var handlers = provider.getCustomErrorHandlers();
    return handlers;
  }

  @Test
  void shouldRecreateStateAfterResetAndInit() {
    // given
    final var resourceProvider = initializedProvider(mock(ExporterEntityCacheProvider.class));
    final var processCache = resourceProvider.getProcessCache();
    final var decisionRequirementsCache = resourceProvider.getDecisionRequirementsCache();
    final var formCache = resourceProvider.getFormCache();
    final var processIndex = resourceProvider.getIndexDescriptor(ProcessIndex.class);
    final var exportHandlersByIdentity =
        Collections.newSetFromMap(new IdentityHashMap<ExportHandler<?, ?>, Boolean>());
    exportHandlersByIdentity.addAll(resourceProvider.getExportHandlers());

    // when
    resourceProvider.reset();
    final var processCacheAfterReset = resourceProvider.getProcessCache();
    final var decisionRequirementsCacheAfterReset = resourceProvider.getDecisionRequirementsCache();
    final var formCacheAfterReset = resourceProvider.getFormCache();
    initProvider(resourceProvider, mock(ExporterEntityCacheProvider.class));

    // then
    assertThat(processCacheAfterReset).isNull();
    assertThat(decisionRequirementsCacheAfterReset).isNull();
    assertThat(formCacheAfterReset).isNull();
    assertThat(resourceProvider.getProcessCache()).isNotSameAs(processCache);
    assertThat(resourceProvider.getDecisionRequirementsCache())
        .isNotSameAs(decisionRequirementsCache);
    assertThat(resourceProvider.getFormCache()).isNotSameAs(formCache);
    assertThat(resourceProvider.getIndexDescriptor(ProcessIndex.class))
        .isNotSameAs(processIndex)
        .extracting(IndexDescriptor::getFullQualifiedName)
        .isEqualTo(processIndex.getFullQualifiedName());
    assertThat(resourceProvider.getExportHandlers())
        .isNotEmpty()
        .noneMatch(exportHandlersByIdentity::contains);
  }

  @Test
  void shouldLoadBatchOperationsIntoCacheFromActiveIndices() {
    // given
    final var cacheProvider = mock(ExporterEntityCacheProvider.class);

    // when
    final var resourceProvider = initializedProvider(cacheProvider);

    // then - batch operations can live in ordinal indices as well as the main index
    final var batchOperationTemplate =
        resourceProvider.getIndexTemplateDescriptor(BatchOperationTemplate.class);
    verify(cacheProvider).getBatchOperationCacheLoader(batchOperationTemplate.getActiveNames());
  }

  @Test
  void shouldIgnoreMissingDocumentErrorsOnlyForConfiguredIndices() {
    // given
    final var resourceProvider = initializedProvider(mock(ExporterEntityCacheProvider.class));
    final var operationIndex =
        resourceProvider.getIndexTemplateDescriptor(OperationTemplate.class).getFullQualifiedName();
    final var batchOperationIndex =
        resourceProvider
            .getIndexTemplateDescriptor(BatchOperationTemplate.class)
            .getFullQualifiedName();
    final var listViewIndex =
        resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class).getFullQualifiedName();
    final var processIndex =
        resourceProvider.getIndexDescriptor(ProcessIndex.class).getFullQualifiedName();
    final var waitStateIndex =
        resourceProvider.getIndexTemplateDescriptor(WaitStateTemplate.class).getFullQualifiedName();
    final var configuredIndices =
        Set.of(operationIndex, batchOperationIndex, listViewIndex, processIndex, waitStateIndex);
    final var customErrorHandlers = resourceProvider.getCustomErrorHandlers();
    // isolate each side of the production `status == 404 || type == document_missing_exception`
    // check so a regression collapsing it to `&&` fails one of these, not just the combined case
    final var missingDocumentByStatusOnly = new Error("missing", "some_other_exception_type", 404);
    final var missingDocumentByTypeOnly = new Error("missing", "document_missing_exception", 400);
    final var versionConflict = new Error("conflict", "version_conflict_engine_exception", 409);

    // then
    configuredIndices.forEach(
        index -> {
          assertThat(
                  catchThrowable(
                      () -> customErrorHandlers.accept(index, missingDocumentByStatusOnly)))
              .isNull();
          assertThat(
                  catchThrowable(
                      () -> customErrorHandlers.accept(index, missingDocumentByTypeOnly)))
              .isNull();
        });

    // exhaustively assert every other index/template still throws, so the "only" claim keeps
    // holding even if a future index is added to the ignore list without updating this test
    final var otherIndices =
        Stream.concat(
                resourceProvider.getIndexDescriptors().stream()
                    .map(IndexDescriptor::getFullQualifiedName),
                resourceProvider.getIndexTemplateDescriptors().stream()
                    .map(IndexTemplateDescriptor::getFullQualifiedName))
            .filter(index -> !configuredIndices.contains(index))
            .toList();
    assertThat(otherIndices).isNotEmpty();
    otherIndices.forEach(
        index ->
            assertThatThrownBy(() -> customErrorHandlers.accept(index, missingDocumentByStatusOnly))
                .isInstanceOf(PersistenceException.class)
                .hasMessage("missing"));

    configuredIndices.forEach(
        index ->
            assertThatThrownBy(() -> customErrorHandlers.accept(index, versionConflict))
                .isInstanceOf(PersistenceException.class)
                .hasMessage("conflict"));
  }

  private DefaultExporterResourceProvider initializedProvider(
      final ExporterEntityCacheProvider cacheProvider) {
    final var resourceProvider = new DefaultExporterResourceProvider();
    initProvider(resourceProvider, cacheProvider);
    return resourceProvider;
  }

  private void initProvider(
      final DefaultExporterResourceProvider resourceProvider,
      final ExporterEntityCacheProvider cacheProvider) {
    final var objectMapper = TestObjectMapper.objectMapper();
    resourceProvider.init(
        new ExporterConfiguration(),
        cacheProvider,
        new ExporterTestContext(),
        new ExporterMetadata(objectMapper),
        objectMapper);
  }

  /**
   * Retrieves the `RecordValue` type parameter `R` from an `ExportHandler<T, R extends
   * RecordValue>`.
   *
   * <p>Special handling for `AuditLogHandler` to extract from the contained transformer.
   */
  @SuppressWarnings("unchecked")
  private static Class<? extends RecordValue> retrieveRecordValueTypeParameterFrom(
      final ExportHandler<?, ?> handler) {
    // For AuditLogHandler, extract RecordValue from the transformer instance, because the handler
    // itself uses generic RecordValue
    if (handler instanceof final AuditLogHandler<?> auditLogHandler) {
      return findRecordValueTypeParameterFromClass(auditLogHandler.getTransformer().getClass());
    }
    if (handler instanceof final AuditLogCleanupHandler<?> auditLogCleanupHandler) {
      return findRecordValueTypeParameterFromClass(
          auditLogCleanupHandler.getTransformer().getClass());
    }

    // For WaitState handlers, extract RecordValue from the transformer instance for the same reason
    if (handler instanceof final WaitStateAddHandler<?> waitStateAddHandler) {
      return findRecordValueTypeParameterFromClass(waitStateAddHandler.getTransformer().getClass());
    }
    if (handler instanceof final WaitStateUpdateHandler<?> waitStateUpdateHandler) {
      return findRecordValueTypeParameterFromClass(
          waitStateUpdateHandler.getTransformer().getClass());
    }
    if (handler instanceof final WaitStateRemoveHandler<?> waitStateRemoveHandler) {
      return findRecordValueTypeParameterFromClass(
          waitStateRemoveHandler.getTransformer().getClass());
    }

    // For regular handlers, extract from class hierarchy
    return findRecordValueTypeParameterFromClass(handler.getClass());
  }

  /**
   * Finds the concrete {@link RecordValue} type parameter from a class hierarchy.
   *
   * <p>This method traverses the class hierarchy (interfaces and superclasses) to find a concrete
   * {@link RecordValue} subtype specified as a type argument. It handles several cases:
   *
   * <ul>
   *   <li><b>Direct implementation:</b> {@code class JobHandler implements ExportHandler<JobEntity,
   *       JobRecordValue>} -> returns {@code JobRecordValue.class}
   *   <li><b>Abstract class extension:</b> {@code class Handler extends
   *       AbstractHandler<IncidentRecordValue>} -> returns {@code IncidentRecordValue.class}
   *   <li><b>Deep hierarchy:</b> Recursively searches parent classes, then implemented interfaces,
   *       when the type argument is not directly visible
   * </ul>
   *
   * @param clazz the class to inspect for {@link RecordValue} type parameters
   * @return the concrete {@link RecordValue} subtype, or {@code null} if not found
   */
  @SuppressWarnings("unchecked")
  private static Class<? extends RecordValue> findRecordValueTypeParameterFromClass(
      final Class<?> clazz) {

    if (clazz == null || clazz.equals(Object.class)) {
      return null;
    }

    // Collect all parameterized types (interfaces + superclass)
    final Stream<ParameterizedType> parameterizedTypes =
        Stream.concat(
                Arrays.stream(clazz.getGenericInterfaces()),
                Stream.ofNullable(clazz.getGenericSuperclass()))
            .filter(ParameterizedType.class::isInstance)
            .map(ParameterizedType.class::cast);

    // Find first RecordValue type argument
    final var result =
        parameterizedTypes
            .flatMap(pt -> Arrays.stream(pt.getActualTypeArguments()))
            .filter(Class.class::isInstance)
            .map(Class.class::cast)
            .filter(RecordValue.class::isAssignableFrom)
            .filter(Class::isInterface)
            .filter(c -> !c.equals(RecordValue.class))
            .findFirst()
            .orElse(null);

    if (result != null) {
      return (Class<? extends RecordValue>) result;
    }

    // Recurse into the superclass first, then into the interfaces, as an interface can bind the
    // type argument itself, e.g. BatchOperationChunkItemsExportHandler<T> extends
    // ExportHandler<T, BatchOperationChunkRecordValue>
    return Stream.concat(
            Stream.ofNullable(clazz.getSuperclass()), Arrays.stream(clazz.getInterfaces()))
        .map(DefaultExporterResourceProviderTest::findRecordValueTypeParameterFromClass)
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(null);
  }

  private static ValueType getExpectedValueType(
      final Class<? extends RecordValue> recordValueClass) {
    return RECORD_VALUE_TO_VALUE_TYPE.get(recordValueClass);
  }

  static Stream<ExporterConfiguration> configProvider() {
    final var configNoPrefix = new ExporterConfiguration();

    final var configWithPrefix = new ExporterConfiguration();
    configWithPrefix.getConnect().setIndexPrefix("global");

    final var configWithComponentNameAsPrefix = new ExporterConfiguration();
    configWithComponentNameAsPrefix.getConnect().setIndexPrefix("operate");

    return Stream.of(configNoPrefix, configWithPrefix, configWithComponentNameAsPrefix);
  }

  private boolean isValidIndexDescriptorName(
      final IndexDescriptor descriptor, final String prefix) {

    return Arrays.stream(ComponentNames.values())
        .map(componentName -> expectedName(descriptor, componentName.toString(), prefix) + "_")
        .anyMatch(
            possibleFullQualifiedName ->
                possibleFullQualifiedName.equals(descriptor.getFullQualifiedName()));
  }

  private boolean isValidIndexTemplateDescriptorName(
      final IndexTemplateDescriptor descriptor, final String prefix) {
    return Arrays.stream(ComponentNames.values())
        .map(
            componentName ->
                expectedName(descriptor, componentName.toString(), prefix) + "_template")
        .anyMatch(
            possibleTemplateName -> possibleTemplateName.equals(descriptor.getTemplateName()));
  }

  private String expectedName(
      final IndexDescriptor descriptor, final String componentName, final String prefix) {
    final var expectedName =
        new ArrayDeque<>(
            List.of(componentName, descriptor.getIndexName(), descriptor.getVersion()));

    if (!prefix.isEmpty()) {
      expectedName.addFirst(prefix);
    }

    return String.join("-", expectedName);
  }

  private static Stream<Arguments> expectedAuditLogTransformers() {
    // Build expected transformers map for partition 1 (all transformers)
    final Map<Class<?>, ValueType> allTransformers =
        AuditLogTransformerRegistry.createAllTransformers().stream()
            .collect(
                Collectors.toMap(
                    AuditLogTransformer::getClass,
                    transformer -> transformer.config().valueType()));

    // Build expected transformers map for other partitions (only all-partition transformers)
    final Map<Class<?>, ValueType> allPartitionTransformers =
        AuditLogTransformerRegistry.createAllPartitionTransformers().stream()
            .collect(
                Collectors.toMap(
                    AuditLogTransformer::getClass,
                    transformer -> transformer.config().valueType()));

    return Stream.of(
        Arguments.arguments(PROCESS_DEFINITION_PARTITION, allTransformers),
        Arguments.arguments(2, allPartitionTransformers));
  }

  private static Map<Class<? extends RecordValue>, ValueType> buildRecordValueToValueTypeMap() {
    return ValueTypeMapping.getAcceptedValueTypes().stream()
        .collect(
            Collectors.toUnmodifiableMap(
                valueType -> ValueTypeMapping.get(valueType).getValueClass(), Function.identity()));
  }
}
