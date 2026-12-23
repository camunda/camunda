/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.report;

import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.CACHE_READ_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.CACHE_WRITE_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.DURATION;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.FREQUENCY;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.INPUT_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.OUTPUT_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.REASONING_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.TOTAL_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.AVERAGE;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.SUM;
import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_DATA_SOURCE;
import static io.camunda.optimize.service.util.importing.ZeebeConstants.ZEEBE_DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.ReportType;
import io.camunda.optimize.dto.optimize.TenantDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.report.AdditionalProcessReportEvaluationFilterDto;
import io.camunda.optimize.dto.optimize.query.report.CommandEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.ReportDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.SingleReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.single.ViewProperty;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.DateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.RollingDateFilterStartDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.instance.RollingDateFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.NoneDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.ProcessReportDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.FilterApplicationLevel;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.InstanceEndDateFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.util.ProcessFilterBuilder;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.AgentModelGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.NoneGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.ProcessGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import io.camunda.optimize.dto.optimize.query.report.single.result.MeasureDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.hyper.HyperMapResultEntryDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.hyper.MapResultEntryDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.db.writer.AgentDefinitionWriter;
import io.camunda.optimize.service.db.writer.AgentRunWriter;
import io.camunda.optimize.service.db.writer.ProcessDefinitionWriter;
import io.camunda.optimize.service.db.writer.ReportWriter;
import io.camunda.optimize.service.exceptions.OptimizeValidationException;
import io.camunda.optimize.service.exceptions.evaluation.ReportEvaluationException;
import io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichment;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.util.tenant.CamundaCCSMTenantAuthorizationService;
import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Evaluates agentRun views against the agent run index the way the seeded agent insights reports
 * do: no stored definitions (the user's definitions are filled in at evaluation), completed runs
 * only through a stored filter, and the date range from the evaluate body.
 */
class AgentRunReportIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final String USER_ID = "testUser";
  private static final DateTimeFormatter DATE_KEY_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
  private static final List<ViewProperty> TOKEN_PROPERTIES =
      List.of(
          TOTAL_TOKENS,
          INPUT_TOKENS,
          OUTPUT_TOKENS,
          CACHE_READ_TOKENS,
          CACHE_WRITE_TOKENS,
          REASONING_TOKENS);

  private static final List<ViewProperty> TOKEN_TYPES_OVER_TIME =
      List.of(INPUT_TOKENS, OUTPUT_TOKENS, CACHE_READ_TOKENS, CACHE_WRITE_TOKENS);

  @BeforeEach
  void enablePhase2() {
    setAgenticPhase2Enabled(true);
  }

  @AfterEach
  void disablePhase2() {
    setAgenticPhase2Enabled(false);
  }

  @Test
  void shouldSumAndAverageEveryTokenViewOverCompletedRuns() {
    // given
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    persistAgentRuns(
        completedRun(processKey, 1L),
        completedRun(processKey, 3L),
        enrichedRunningRun(processKey, 100L));
    final String reportId = createAgentRunReport(TOKEN_PROPERTIES, completedRunsOnly());

    // when
    final List<MeasureDto<?>> measures = evaluateMeasures(reportId, noExtraFilters());

    // then each token field of the two completed runs is summed and averaged; the running run
    // is left out
    final List<org.assertj.core.groups.Tuple> expected = new ArrayList<>();
    for (final ViewProperty property : TOKEN_PROPERTIES) {
      final double factor = tokenFactor(property);
      expected.add(tuple(property, SUM, factor * 4));
      expected.add(tuple(property, AVERAGE, factor * 2));
    }
    assertThat(measures)
        .extracting(
            MeasureDto::getProperty,
            measure -> measure.getAggregationType().getType(),
            MeasureDto::getData)
        .containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void shouldSumAndAverageTheDurationOfCompletedRunsThatHaveOne() {
    // given two completed runs with a duration, one the enrichment job gave none, and a running
    // run
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final AgentRunDto shortRun = completedRun(processKey, 1L);
    shortRun.setActiveDurationMs(1_000L);
    final AgentRunDto longRun = completedRun(processKey, 1L);
    longRun.setActiveDurationMs(3_000L);
    final AgentRunDto running = runningRun(processKey, 1L);
    running.setActiveDurationMs(100_000L);
    persistAgentRuns(shortRun, longRun, completedRun(processKey, 1L), running);
    final String reportId = createAgentRunReport(List.of(DURATION), completedRunsOnly());

    // when
    final List<MeasureDto<?>> measures = evaluateMeasures(reportId, noExtraFilters());

    // then the run without a duration is left out of the average instead of counted as zero
    assertThat(measures)
        .extracting(
            MeasureDto::getProperty,
            measure -> measure.getAggregationType().getType(),
            MeasureDto::getData)
        .containsExactlyInAnyOrder(
            tuple(DURATION, SUM, 4_000.0), tuple(DURATION, AVERAGE, 2_000.0));
  }

  @Test
  void shouldCountCompletedRuns() {
    // given
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    persistAgentRuns(
        completedRun(processKey, 1L),
        completedRun(processKey, 2L),
        enrichedRunningRun(processKey, 3L));
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());

    // when
    final CommandEvaluationResult<?> result =
        evaluate(reportId, noExtraFilters()).getFirstCommandResult();

    // then
    assertThat(result.getMeasures()).singleElement().extracting(MeasureDto::getData).isEqualTo(2.0);
    assertThat(result.getInstanceCount()).isEqualTo(2L);
  }

  @Test
  void shouldOnlyCountRunsTheEnrichmentJobHasEnriched() {
    // given an enriched run, a run the job has not enriched yet, and a run the job gave up on
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final AgentRunDto notEnrichedYet = completedRun(processKey, 2L);
    notEnrichedYet.setEnrichedAt(null);
    final AgentRunDto givenUp = completedRun(processKey, 4L);
    givenUp.setEnrichedAt(AgentRunEnrichment.ENRICHMENT_GAVE_UP);
    persistAgentRuns(completedRun(processKey, 1L), notEnrichedYet, givenUp);
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());

    // when
    final CommandEvaluationResult<?> result =
        evaluate(reportId, noExtraFilters()).getFirstCommandResult();

    // then
    assertThat(result.getMeasures()).singleElement().extracting(MeasureDto::getData).isEqualTo(1.0);
    assertThat(result.getInstanceCount()).isEqualTo(1L);
  }

  @Test
  void shouldOnlyCountRunsThatEndedInTheDateRange() {
    // given
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final AgentRunDto oldRun = completedRun(processKey, 5L);
    oldRun.setEndDate(OffsetDateTime.now().minusDays(30));
    persistAgentRuns(completedRun(processKey, 1L), oldRun);
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());

    // when
    final CommandEvaluationResult<?> result =
        evaluate(reportId, endedInLast(7, DateUnit.DAYS)).getFirstCommandResult();

    // then
    assertThat(result.getMeasures()).singleElement().extracting(MeasureDto::getData).isEqualTo(1.0);
    assertThat(result.getInstanceCount()).isEqualTo(1L);
  }

  @Test
  void shouldOnlyCountRunsOfProcessDefinitionsInTheUsersTenants() {
    // given a visible process, and runs of a process the user's tenants do not contain
    final String visibleKey = uniqueKey();
    final String hiddenKey = uniqueKey();
    persistAgenticProcess(visibleKey, ZEEBE_DEFAULT_TENANT_ID);
    final AgentRunDto hiddenTenantRun = completedRun(visibleKey, 7L);
    hiddenTenantRun.setTenantId("tenant-the-user-cannot-see");
    persistAgentRuns(completedRun(visibleKey, 1L), completedRun(hiddenKey, 5L), hiddenTenantRun);
    final String reportId = createAgentRunReport(List.of(TOTAL_TOKENS), completedRunsOnly());

    // when
    final List<MeasureDto<?>> measures = evaluateMeasures(reportId, noExtraFilters());

    // then
    assertThat(measures)
        .extracting(measure -> measure.getAggregationType().getType(), MeasureDto::getData)
        .containsExactlyInAnyOrder(
            tuple(SUM, tokenFactor(TOTAL_TOKENS)), tuple(AVERAGE, tokenFactor(TOTAL_TOKENS)));
  }

  @Test
  void shouldReturnNoRunsWhenTheUserSeesNoProcessDefinition() {
    // given runs, but no imported process definition
    persistAgentRuns(completedRun(uniqueKey(), 1L));
    final String tokensReportId = createAgentRunReport(List.of(TOTAL_TOKENS), completedRunsOnly());
    final String countReportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());

    // when
    final List<MeasureDto<?>> tokenMeasures = evaluateMeasures(tokensReportId, noExtraFilters());
    final List<MeasureDto<?>> countMeasures = evaluateMeasures(countReportId, noExtraFilters());

    // then sums and counts are 0, averages have no value
    assertThat(tokenMeasures)
        .extracting(measure -> measure.getAggregationType().getType(), MeasureDto::getData)
        .containsExactlyInAnyOrder(tuple(SUM, 0.0), tuple(AVERAGE, null));
    assertThat(countMeasures).singleElement().extracting(MeasureDto::getData).isEqualTo(0.0);
  }

  @Test
  void shouldOnlyCountRunsOfAgentsWithAnImportedDefinition() {
    // given two agents of one process, and only the first agent's definition imported
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final AgentRunDto runOfUndefinedAgent = completedRun(processKey, 5L);
    runOfUndefinedAgent.setAgentId(processKey + ":agent-without-definition");
    persistAgentRuns(completedRun(processKey, 1L), runOfUndefinedAgent);
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());

    // when
    final CommandEvaluationResult<?> result =
        evaluate(reportId, noExtraFilters()).getFirstCommandResult();

    // then only the run of the defined agent is counted
    assertThat(result.getMeasures()).singleElement().extracting(MeasureDto::getData).isEqualTo(1.0);
    assertThat(result.getInstanceCount()).isEqualTo(1L);
  }

  @Test
  void shouldOnlyCountRunsOfAgentsDefinedOnTheRunsTenant() {
    // given a process on two tenants the user may see, with the agent only defined on tenant A
    final String tenantA = "tenant-a-" + UUID.randomUUID();
    final String tenantB = "tenant-b-" + UUID.randomUUID();
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, tenantA);
    persistProcessDefinition(processKey, tenantB);
    final AgentRunDto runOnTenantA = completedRun(processKey, 1L);
    runOnTenantA.setTenantId(tenantA);
    final AgentRunDto runOnTenantB = completedRun(processKey, 5L);
    runOnTenantB.setTenantId(tenantB);
    persistAgentRuns(runOnTenantA, runOnTenantB);
    final String reportId = createAgentRunReport(List.of(TOTAL_TOKENS), completedRunsOnly());

    // when
    final List<MeasureDto<?>> measures =
        withUserAuthorizedFor(
            List.of(tenantA, tenantB),
            userId -> evaluateMeasures(userId, reportId, noExtraFilters()));

    // then only the run on tenant A, where the agent has a definition, is counted
    assertThat(measures)
        .extracting(measure -> measure.getAggregationType().getType(), MeasureDto::getData)
        .containsExactlyInAnyOrder(
            tuple(SUM, tokenFactor(TOTAL_TOKENS)), tuple(AVERAGE, tokenFactor(TOTAL_TOKENS)));
  }

  @Test
  void shouldSumTokensPerModelKeyedByProviderAndModel() {
    // given the same model through two providers, another model, a run without a model, and one
    // without provider or model
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    persistAgentRuns(
        completedRun(processKey, 1L, "anthropic", "claude-sonnet-5"),
        completedRun(processKey, 2L, "anthropic", "claude-sonnet-5"),
        completedRun(processKey, 4L, "bedrock", "claude-sonnet-5"),
        completedRun(processKey, 8L, "openai", "gpt-4o"),
        completedRun(processKey, 16L, "openai", null),
        completedRun(processKey, 32L, null, null),
        withModel(enrichedRunningRun(processKey, 100L), "openai", "gpt-4o"));
    final var properties =
        List.of(INPUT_TOKENS, OUTPUT_TOKENS, TOTAL_TOKENS, CACHE_READ_TOKENS, CACHE_WRITE_TOKENS);
    final String reportId =
        createAgentRunReport(properties, new AgentModelGroupByDto(), new NoneDistributedByDto());

    // when
    final List<MeasureDto<?>> measures = evaluateMeasures(reportId, noExtraFilters());

    // then each measure sums the completed runs per provider:model, with the same keys sorted by
    // key, so the per-model sums add up to the total of all runs
    assertThat(measures).extracting(MeasureDto::getProperty).containsExactlyElementsOf(properties);
    assertThat(measures)
        .allSatisfy(
            measure -> {
              final double factor = tokenFactor(measure.getProperty());
              assertThat(mapData(measure))
                  .extracting(
                      MapResultEntryDto::getKey,
                      MapResultEntryDto::getLabel,
                      MapResultEntryDto::getValue)
                  .containsExactly(
                      tuple("anthropic:claude-sonnet-5", "claude-sonnet-5", factor * 3),
                      tuple("bedrock:claude-sonnet-5", "claude-sonnet-5", factor * 4),
                      tuple("openai:gpt-4o", "gpt-4o", factor * 8),
                      tuple("openai:unknown", "unknown", factor * 16),
                      tuple("unknown:unknown", "unknown", factor * 32));
            });
  }

  @Test
  void shouldSumTotalTokensPerEndDayAndModelWithinTheDateRange() {
    // given runs on two days in the range, and a run of another model before it
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final OffsetDateTime recently = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1);
    final OffsetDateTime threeDaysAgo = recently.minusDays(3);
    persistAgentRuns(
        endedAt(completedRun(processKey, 1L, "anthropic", "claude-sonnet-5"), recently),
        endedAt(completedRun(processKey, 2L, "openai", "gpt-4o"), recently),
        endedAt(completedRun(processKey, 4L, "anthropic", "claude-sonnet-5"), threeDaysAgo),
        endedAt(completedRun(processKey, 8L, "mistral", "large"), recently.minusDays(30)));
    final String reportId = createTokensByModelOverTimeReport();

    // when
    final List<HyperMapResultEntryDto> buckets =
        hyperMapData(evaluateMeasures(reportId, endedInLast(7, DateUnit.DAYS)));

    // then each day sums its own runs' total tokens per model
    final double factor = tokenFactor(TOTAL_TOKENS);
    assertThat(buckets)
        .filteredOn(
            bucket ->
                bucket.getKey().equals(dayKey(threeDaysAgo))
                    || bucket.getKey().equals(dayKey(recently)))
        .extracting(HyperMapResultEntryDto::getKey, bucket -> modelTotals(bucket))
        .containsExactly(
            tuple(
                dayKey(threeDaysAgo),
                List.of(
                    tuple("anthropic:claude-sonnet-5", factor * 4), tuple("openai:gpt-4o", null))),
            tuple(
                dayKey(recently),
                List.of(
                    tuple("anthropic:claude-sonnet-5", factor * 1),
                    tuple("openai:gpt-4o", factor * 2))));
    // and every day, also one without runs, lists all models of the range and only those
    assertThat(buckets)
        .hasSizeGreaterThan(2)
        .allSatisfy(
            bucket ->
                assertThat(bucket.getValue())
                    .extracting(MapResultEntryDto::getKey)
                    .containsExactly("anthropic:claude-sonnet-5", "openai:gpt-4o"));
    // and no bucket starts before the date range
    assertThat(buckets)
        .allSatisfy(
            bucket ->
                assertThat(parseKey(bucket.getKey()))
                    .isAfterOrEqualTo(recently.minusDays(8).truncatedTo(ChronoUnit.DAYS)));
  }

  @Test
  void shouldBucketByTheDateUnitTheEvaluationAsksFor() {
    // given runs in two different weeks of the range
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final OffsetDateTime recently = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1);
    final OffsetDateTime tenDaysAgo = recently.minusDays(10);
    persistAgentRuns(
        endedAt(completedRun(processKey, 1L, "anthropic", "claude-sonnet-5"), recently),
        endedAt(completedRun(processKey, 2L, "openai", "gpt-4o"), recently),
        endedAt(completedRun(processKey, 4L, "anthropic", "claude-sonnet-5"), tenDaysAgo));
    final String reportId = createTokensByModelOverTimeReport();
    final AdditionalProcessReportEvaluationFilterDto weekly = endedInLast(30, DateUnit.DAYS);
    weekly.setGroupByDateUnit(AggregateByDateUnit.WEEK);

    // when
    final List<HyperMapResultEntryDto> buckets = hyperMapData(evaluateMeasures(reportId, weekly));

    // then every bucket starts on a Monday
    assertThat(buckets)
        .isNotEmpty()
        .allSatisfy(
            bucket ->
                assertThat(parseKey(bucket.getKey()).getDayOfWeek()).isEqualTo(DayOfWeek.MONDAY));
    // and each week sums its own runs' total tokens per model
    final double factor = tokenFactor(TOTAL_TOKENS);
    assertThat(buckets)
        .filteredOn(bucket -> !bucket.getValue().stream().allMatch(e -> e.getValue() == null))
        .extracting(HyperMapResultEntryDto::getKey, bucket -> modelTotals(bucket))
        .containsExactly(
            tuple(
                weekKey(tenDaysAgo),
                List.of(
                    tuple("anthropic:claude-sonnet-5", factor * 4), tuple("openai:gpt-4o", null))),
            tuple(
                weekKey(recently),
                List.of(
                    tuple("anthropic:claude-sonnet-5", factor * 1),
                    tuple("openai:gpt-4o", factor * 2))));
  }

  @Test
  void shouldSumEachTokenTypePerEndDayWithTheSameDays() {
    // given runs on two days in the range, a run before it, and a running run
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final OffsetDateTime recently = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1);
    final OffsetDateTime threeDaysAgo = recently.minusDays(3);
    persistAgentRuns(
        endedAt(completedRun(processKey, 1L), recently),
        endedAt(completedRun(processKey, 2L), recently),
        endedAt(completedRun(processKey, 4L), threeDaysAgo),
        endedAt(completedRun(processKey, 8L), recently.minusDays(30)),
        enrichedRunningRun(processKey, 100L));
    final String reportId = createTokensByTypeOverTimeReport();

    // when
    final List<MeasureDto<?>> measures = evaluateMeasures(reportId, endedInLast(7, DateUnit.DAYS));

    // then each token type sums the runs that ended on the day, and is zero on days without runs
    assertThat(measures)
        .extracting(MeasureDto::getProperty)
        .containsExactlyElementsOf(TOKEN_TYPES_OVER_TIME);
    assertThat(measures)
        .allSatisfy(
            measure -> {
              final double factor = tokenFactor(measure.getProperty());
              assertThat(mapData(measure))
                  .hasSizeGreaterThan(2)
                  .allSatisfy(
                      day ->
                          assertThat(day.getValue())
                              .isEqualTo(
                                  day.getKey().equals(dayKey(recently))
                                      ? factor * 3
                                      : day.getKey().equals(dayKey(threeDaysAgo))
                                          ? factor * 4
                                          : 0.0))
                  .extracting(MapResultEntryDto::getKey)
                  .contains(dayKey(threeDaysAgo), dayKey(recently));
            });
    // and every token type has the same days in the same order
    assertThat(measures)
        .extracting(measure -> dateKeys(measure))
        .containsOnly(dateKeys(measures.get(0)));
    assertThat(dateKeys(measures.get(0))).isSorted();
  }

  @Test
  void shouldSumEachTokenTypePerEndWeek() {
    // given runs in two different weeks of the range
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final OffsetDateTime recently = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1);
    final OffsetDateTime tenDaysAgo = recently.minusDays(10);
    persistAgentRuns(
        endedAt(completedRun(processKey, 1L), recently),
        endedAt(completedRun(processKey, 2L), recently),
        endedAt(completedRun(processKey, 4L), tenDaysAgo));
    final String reportId = createTokensByTypeOverTimeReport();
    final AdditionalProcessReportEvaluationFilterDto weekly = endedInLast(30, DateUnit.DAYS);
    weekly.setGroupByDateUnit(AggregateByDateUnit.WEEK);

    // when
    final List<MeasureDto<?>> measures = evaluateMeasures(reportId, weekly);

    // then
    assertThat(measures).hasSameSizeAs(TOKEN_TYPES_OVER_TIME);
    assertThat(measures)
        .allSatisfy(
            measure -> {
              final double factor = tokenFactor(measure.getProperty());
              assertThat(mapData(measure))
                  .allSatisfy(
                      week ->
                          assertThat(parseKey(week.getKey()).getDayOfWeek())
                              .isEqualTo(DayOfWeek.MONDAY));
              assertThat(mapData(measure))
                  .filteredOn(week -> week.getValue() != 0.0)
                  .extracting(MapResultEntryDto::getKey, MapResultEntryDto::getValue)
                  .containsExactly(
                      tuple(weekKey(tenDaysAgo), factor * 4), tuple(weekKey(recently), factor * 3));
            });
    assertThat(measures)
        .extracting(measure -> dateKeys(measure))
        .containsOnly(dateKeys(measures.get(0)));
  }

  @Test
  void shouldRejectFiltersThatAgentRunsDoNotSupport() {
    // given
    final String processKey = uniqueKey();
    persistAgenticProcess(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final String reportId =
        createAgentRunReport(
            List.of(FREQUENCY),
            ProcessFilterBuilder.filter().runningInstancesOnly().add().buildList());

    // when / then
    assertThatThrownBy(() -> evaluate(reportId, noExtraFilters()))
        .isInstanceOf(ReportEvaluationException.class)
        .hasRootCauseInstanceOf(OptimizeValidationException.class);
  }

  @Test
  void shouldRejectUnsupportedFiltersSentWithTheEvaluation() {
    // given a variable filter for a variable the report does not know, which the evaluation
    // would otherwise drop and evaluate without
    final String processKey = uniqueKey();
    persistProcessDefinition(processKey, ZEEBE_DEFAULT_TENANT_ID);
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());
    final var variableFilter =
        new AdditionalProcessReportEvaluationFilterDto(
            ProcessFilterBuilder.filter()
                .variable()
                .booleanType()
                .name(uniqueKey())
                .booleanTrue()
                .add()
                .buildList());

    // when / then
    assertThatThrownBy(() -> evaluate(reportId, variableFilter))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("not supported for agentRun views");
  }

  @Test
  void shouldHideAgentRunReportsWhenPhase2IsOff() {
    // given
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());
    setAgenticPhase2Enabled(false);

    // when / then
    assertThatThrownBy(() -> evaluate(reportId, noExtraFilters()))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldRejectEditingAndDeletingAgentInsightsReports() {
    // given
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());
    final ReportService reportService = embeddedOptimizeExtension.getBean(ReportService.class);
    final var update =
        new SingleProcessReportDefinitionRequestDto(
            agentRunReportData(List.of(TOTAL_TOKENS), List.of()));
    update.setName("Edited agent runs");

    // when / then
    assertThatThrownBy(
            () -> reportService.updateSingleProcessReport(reportId, update, USER_ID, true))
        .isInstanceOf(OptimizeValidationException.class)
        .hasMessageContaining("System-generated reports cannot be updated");
    assertThatThrownBy(() -> reportService.deleteReportAsUser(USER_ID, reportId, true))
        .isInstanceOf(OptimizeValidationException.class)
        .hasMessageContaining("System-generated reports cannot be deleted");
  }

  @Test
  void shouldKeepAgentInsightsReportsOutOfTheReportPickerAndCount() {
    // given
    final String reportId = createAgentRunReport(List.of(FREQUENCY), completedRunsOnly());
    final ReportReader reportReader = embeddedOptimizeExtension.getBean(ReportReader.class);
    assertThat(reportReader.getReport(reportId)).isPresent();

    // when
    final List<ReportDefinitionDto> pickerReports = reportReader.getAllPrivateReportsOmitXml();
    final long processReportCount = reportReader.getReportCount(ReportType.PROCESS);

    // then
    assertThat(pickerReports).extracting(ReportDefinitionDto::getId).doesNotContain(reportId);
    assertThat(processReportCount).isZero();
  }

  private String createAgentRunReport(
      final List<ViewProperty> properties, final List<ProcessFilterDto<?>> filters) {
    return saveReport(agentRunReportData(properties, filters));
  }

  private String createAgentRunReport(
      final List<ViewProperty> properties,
      final ProcessGroupByDto<?> groupBy,
      final ProcessReportDistributedByDto<?> distributedBy) {
    final ProcessReportDataDto data = agentRunReportData(properties, completedRunsOnly());
    data.setGroupBy(groupBy);
    data.setDistributedBy(distributedBy);
    data.getConfiguration().setAggregationTypes(new AggregationDto(SUM));
    return saveReport(data);
  }

  private String createTokensByModelOverTimeReport() {
    final var byDay = new EndDateGroupByDto();
    byDay.setValue(new DateGroupByValueDto(AggregateByDateUnit.DAY));
    return createAgentRunReport(List.of(TOTAL_TOKENS), byDay, new AgentModelDistributedByDto());
  }

  private String createTokensByTypeOverTimeReport() {
    final EndDateGroupByDto byDay = new EndDateGroupByDto();
    byDay.setValue(new DateGroupByValueDto(AggregateByDateUnit.DAY));
    return createAgentRunReport(TOKEN_TYPES_OVER_TIME, byDay, new NoneDistributedByDto());
  }

  private String saveReport(final ProcessReportDataDto data) {
    final String reportId = "agent-run-report-" + UUID.randomUUID();
    embeddedOptimizeExtension
        .getBean(ReportWriter.class)
        .createOrUpdateSingleProcessReport(reportId, null, data, "Agent runs", null, null);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
    return reportId;
  }

  @SuppressWarnings("unchecked")
  private static List<MapResultEntryDto> mapData(final MeasureDto<?> measure) {
    return (List<MapResultEntryDto>) measure.getData();
  }

  private static List<String> dateKeys(final MeasureDto<?> measure) {
    return mapData(measure).stream().map(MapResultEntryDto::getKey).toList();
  }

  @SuppressWarnings("unchecked")
  private static List<HyperMapResultEntryDto> hyperMapData(final List<MeasureDto<?>> measures) {
    assertThat(measures).hasSize(1);
    return (List<HyperMapResultEntryDto>) measures.get(0).getData();
  }

  private static List<org.assertj.core.groups.Tuple> modelTotals(
      final HyperMapResultEntryDto bucket) {
    return bucket.getValue().stream()
        .map(entry -> tuple(entry.getKey(), entry.getValue()))
        .toList();
  }

  private static String dayKey(final OffsetDateTime dateTime) {
    return DATE_KEY_FORMAT.format(dateTime.truncatedTo(ChronoUnit.DAYS));
  }

  private static String weekKey(final OffsetDateTime dateTime) {
    return dayKey(dateTime.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)));
  }

  private static OffsetDateTime parseKey(final String key) {
    return OffsetDateTime.parse(key, DATE_KEY_FORMAT);
  }

  private static ProcessReportDataDto agentRunReportData(
      final List<ViewProperty> properties, final List<ProcessFilterDto<?>> filters) {
    final var data =
        ProcessReportDataDto.builder()
            .definitions(new ArrayList<>())
            .view(new ProcessViewDto(ProcessViewEntity.AGENT_RUN, properties))
            .groupBy(new NoneGroupByDto())
            .filter(new ArrayList<>(filters))
            .agentInsightsReport(true)
            .build();
    data.getConfiguration()
        .setAggregationTypes(new AggregationDto(SUM), new AggregationDto(AVERAGE));
    return data;
  }

  private List<MeasureDto<?>> evaluateMeasures(
      final String reportId, final AdditionalProcessReportEvaluationFilterDto filters) {
    return evaluateMeasures(USER_ID, reportId, filters);
  }

  private List<MeasureDto<?>> evaluateMeasures(
      final String userId,
      final String reportId,
      final AdditionalProcessReportEvaluationFilterDto filters) {
    final List<MeasureDto<?>> measures = new ArrayList<>();
    evaluate(userId, reportId, filters)
        .getCommandEvaluationResults()
        .forEach(result -> measures.addAll(result.getMeasures()));
    return measures;
  }

  private SingleReportEvaluationResult<?> evaluate(
      final String reportId, final AdditionalProcessReportEvaluationFilterDto filters) {
    return evaluate(USER_ID, reportId, filters);
  }

  private SingleReportEvaluationResult<?> evaluate(
      final String userId,
      final String reportId,
      final AdditionalProcessReportEvaluationFilterDto filters) {
    return (SingleReportEvaluationResult<?>)
        embeddedOptimizeExtension
            .getBean(ReportEvaluationService.class)
            .evaluateSavedReportWithAdditionalFilters(
                userId, ZoneId.of("UTC"), reportId, filters, null)
            .getEvaluationResult();
  }

  /** A process definition with one agent, {@code <key>:agent}, the agent id of the test runs. */
  private void persistAgenticProcess(final String key, final String tenantId) {
    persistProcessDefinition(key, tenantId);
    final var agentDefinition = new AgentDefinitionDto();
    agentDefinition.setAgentId(key + ":agent");
    agentDefinition.setTenantId(tenantId);
    agentDefinition.setProcessDefinitionKey(key);
    agentDefinition.setFlowNodeId("agent");
    agentDefinition.setName("Agent");
    agentDefinition.setAgentType("AI_AGENT_TASK");
    agentDefinition.setProcessDefinitionVersions(List.of("1"));
    embeddedOptimizeExtension
        .getBean(DatabaseClient.class)
        .executeImportRequestsAsBulk(
            "test agent definitions",
            embeddedOptimizeExtension
                .getBean(AgentDefinitionWriter.class)
                .generateAgentDefinitionImports(List.of(agentDefinition)),
            false);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  private void persistProcessDefinition(final String key, final String tenantId) {
    embeddedOptimizeExtension
        .getBean(ProcessDefinitionWriter.class)
        .importProcessDefinitions(
            List.of(
                ProcessDefinitionOptimizeDto.builder()
                    .id(key + ":1:" + tenantId)
                    .key(key)
                    .version("1")
                    .name(key)
                    .dataSource(new ZeebeDataSourceDto("test-source", 1))
                    .tenantId(tenantId)
                    .bpmn20Xml("<definitions/>")
                    .build()));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  private void persistAgentRuns(final AgentRunDto... runs) {
    embeddedOptimizeExtension
        .getBean(DatabaseClient.class)
        .executeImportRequestsAsBulk(
            "test agent runs",
            embeddedOptimizeExtension
                .getBean(AgentRunWriter.class)
                .generateAgentRunImports(List.of(runs)),
            false);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  /**
   * Gives every token field of a run a different multiple of {@code unit}, so a wrong field mapping
   * changes the result.
   */
  private static AgentRunDto completedRun(final String processKey, final long unit) {
    final AgentRunDto run = runningRun(processKey, unit);
    run.setEndDate(OffsetDateTime.now().minusHours(1));
    // the enrichment job has enriched the run, so the report shows it
    run.setEnrichedAt(run.getEndDate().plusSeconds(10));
    run.setStatus("COMPLETED");
    return run;
  }

  private static AgentRunDto completedRun(
      final String processKey, final long unit, final String provider, final String model) {
    return withModel(completedRun(processKey, unit), provider, model);
  }

  private static AgentRunDto withModel(
      final AgentRunDto run, final String provider, final String model) {
    run.setProvider(provider);
    run.setModel(model);
    return run;
  }

  private static AgentRunDto endedAt(final AgentRunDto run, final OffsetDateTime endDate) {
    run.setEndDate(endDate);
    run.setEnrichedAt(endDate.plusSeconds(10));
    run.setStartDate(endDate.minusMinutes(5));
    return run;
  }

  /**
   * A running run with {@code enrichedAt}, so that only the completed-runs filter of the report
   * leaves it out.
   */
  private static AgentRunDto enrichedRunningRun(final String processKey, final long unit) {
    final AgentRunDto run = runningRun(processKey, unit);
    run.setEnrichedAt(OffsetDateTime.now().minusMinutes(30));
    return run;
  }

  private static AgentRunDto runningRun(final String processKey, final long unit) {
    final var run = new AgentRunDto();
    run.setAgentInstanceId(UUID.randomUUID().toString());
    run.setAgentId(processKey + ":agent");
    run.setProcessDefinitionKey(processKey);
    run.setProcessDefinitionId(processKey + ":1:1");
    run.setProcessDefinitionVersion("1");
    run.setProcessInstanceId(UUID.randomUUID().toString());
    run.setTenantId(ZEEBE_DEFAULT_TENANT_ID);
    run.setStartDate(OffsetDateTime.now().minusHours(2));
    run.setStatus("ACTIVE");
    run.setTotalTokens((long) tokenFactor(TOTAL_TOKENS) * unit);
    run.setInputTokens((long) tokenFactor(INPUT_TOKENS) * unit);
    run.setOutputTokens((long) tokenFactor(OUTPUT_TOKENS) * unit);
    run.setCacheReadTokens((long) tokenFactor(CACHE_READ_TOKENS) * unit);
    run.setCacheWriteTokens((long) tokenFactor(CACHE_WRITE_TOKENS) * unit);
    run.setReasoningTokens((long) tokenFactor(REASONING_TOKENS) * unit);
    return run;
  }

  private static double tokenFactor(final ViewProperty property) {
    return 10.0 * (TOKEN_PROPERTIES.indexOf(property) + 1);
  }

  private static List<ProcessFilterDto<?>> completedRunsOnly() {
    return ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList();
  }

  private static AdditionalProcessReportEvaluationFilterDto noExtraFilters() {
    return new AdditionalProcessReportEvaluationFilterDto(List.of());
  }

  private static AdditionalProcessReportEvaluationFilterDto endedInLast(
      final long value, final DateUnit unit) {
    final var filter = new InstanceEndDateFilterDto();
    filter.setData(new RollingDateFilterDataDto(new RollingDateFilterStartDto(value, unit)));
    filter.setFilterLevel(FilterApplicationLevel.INSTANCE);
    return new AdditionalProcessReportEvaluationFilterDto(List.of(filter));
  }

  private void setAgenticPhase2Enabled(final boolean enabled) {
    embeddedOptimizeExtension
        .getConfigurationService()
        .getAgenticPhase2Configuration()
        .setEnabled(enabled);
    embeddedOptimizeExtension.reloadConfiguration();
  }

  /**
   * Tenant authorizations come from Identity through {@link CCSMTokenService}; it is swapped on the
   * shared authorization service for the call instead of replaced as a bean, which would start a
   * second Spring context.
   */
  private <T> T withUserAuthorizedFor(
      final List<String> tenantIds, final Function<String, T> callAsUser) {
    final CamundaCCSMTenantAuthorizationService tenantAuthorizationService =
        embeddedOptimizeExtension.getBean(CamundaCCSMTenantAuthorizationService.class);
    final Object originalTokenService =
        ReflectionTestUtils.getField(tenantAuthorizationService, "ccsmTokenService");
    // a new user per call, because authorized tenants are cached per user
    final String userId = "user-" + UUID.randomUUID();
    final String token = "token-" + userId;
    final CCSMTokenService tokenService = mock(CCSMTokenService.class);
    when(tokenService.getCurrentUserIdFromAuthToken()).thenReturn(Optional.of(userId));
    when(tokenService.getCurrentUserAuthToken()).thenReturn(Optional.of(token));
    when(tokenService.getAuthorizedTenantsFromToken(token))
        .thenReturn(
            tenantIds.stream()
                .map(tenantId -> new TenantDto(tenantId, tenantId, ZEEBE_DATA_SOURCE))
                .toList());
    embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(true);
    ReflectionTestUtils.setField(tenantAuthorizationService, "ccsmTokenService", tokenService);
    try {
      return callAsUser.apply(userId);
    } finally {
      ReflectionTestUtils.setField(
          tenantAuthorizationService, "ccsmTokenService", originalTokenService);
      embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(false);
    }
  }

  private static String uniqueKey() {
    return "agentic-process-" + UUID.randomUUID();
  }
}
