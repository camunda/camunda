/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.test.util.decision;

import io.camunda.optimize.dto.optimize.query.report.single.decision.filter.EvaluationDateFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.decision.filter.InputVariableFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.decision.filter.OutputVariableFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.FilterOperator;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.OperatorMultipleValuesFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.DateFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.DateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.RelativeDateFilterStartDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.RollingDateFilterStartDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.instance.FixedDateFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.instance.RelativeDateFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.instance.RollingDateFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.variable.BooleanVariableFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.variable.DateVariableFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.variable.DoubleVariableFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.variable.OperatorMultipleValuesVariableFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.variable.StringVariableFilterDataDto;
import io.camunda.optimize.dto.optimize.query.variable.VariableType;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class DecisionFilterUtilHelper {

  public static EvaluationDateFilterDto createFixedEvaluationDateFilter(
      final OffsetDateTime startDate, final OffsetDateTime endDate) {
    final var fixedDateFilterDataDto = new FixedDateFilterDataDto(startDate, endDate);
    final var filter = new EvaluationDateFilterDto();
    filter.setData(fixedDateFilterDataDto);
    return filter;
  }

  public static EvaluationDateFilterDto createRollingEvaluationDateFilter(
      final Long value, final DateUnit unit) {
    final var filterData = new RollingDateFilterDataDto(new RollingDateFilterStartDto(value, unit));
    final var filter = new EvaluationDateFilterDto();
    filter.setData(filterData);
    return filter;
  }

  public static EvaluationDateFilterDto createRelativeEvaluationDateFilter(
      final Long value, final DateUnit unit) {
    final var evaluationDate = new RelativeDateFilterStartDto(value, unit);
    final var filterData = new RelativeDateFilterDataDto(evaluationDate);
    final var filter = new EvaluationDateFilterDto();
    filter.setData(filterData);
    return filter;
  }

  public static InputVariableFilterDto createStringInputVariableFilter(
      final String variableName, final FilterOperator operator, final String... variableValues) {
    final var data =
        new StringVariableFilterDataDto(variableName, operator, Arrays.asList(variableValues));
    final var variableFilterDto = new InputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static InputVariableFilterDto createNumericInputVariableFilter(
      final String variableName, final FilterOperator operator, final String... variableValues) {
    final var data =
        new DoubleVariableFilterDataDto(variableName, operator, Arrays.asList(variableValues));
    final var variableFilterDto = new InputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static InputVariableFilterDto createDateInputVariableFilter(
      final String variableName, final DateFilterDataDto<?> dateFilterDataDto) {
    final var data = new DateVariableFilterDataDto(variableName, dateFilterDataDto);
    final var variableFilterDto = new InputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static InputVariableFilterDto createBooleanInputVariableFilter(
      final String variableName, final Boolean variableValue) {
    final var data =
        new BooleanVariableFilterDataDto(variableName, Collections.singletonList(variableValue));
    final var variableFilterDto = new InputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static InputVariableFilterDto createNumericInputVariableFilter(
      final String variableName,
      final VariableType variableType,
      final FilterOperator operator,
      final List<String> variableValues) {
    final var subData = new OperatorMultipleValuesFilterDataDto(operator, variableValues);
    final var data =
        new OperatorMultipleValuesVariableFilterDataDto(variableName, variableType, subData);

    final var variableFilterDto = new InputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static InputVariableFilterDto createFixedDateInputVariableFilter(
      final String variableName, final OffsetDateTime startDate, final OffsetDateTime endDate) {
    return createDateInputVariableFilter(
        variableName, new FixedDateFilterDataDto(startDate, endDate));
  }

  public static InputVariableFilterDto createRollingDateInputVariableFilter(
      final String variableName, final Long value, final DateUnit unit) {
    return createDateInputVariableFilter(
        variableName, new RollingDateFilterDataDto(new RollingDateFilterStartDto(value, unit)));
  }

  public static InputVariableFilterDto createRelativeDateInputVariableFilter(
      final String variableName, final Long value, final DateUnit unit) {
    return createDateInputVariableFilter(
        variableName, new RelativeDateFilterDataDto(new RelativeDateFilterStartDto(value, unit)));
  }

  public static InputVariableFilterDto createBooleanInputVariableFilter(
      final String variableName, final List<Boolean> variableValues) {
    final var data = new BooleanVariableFilterDataDto(variableName, variableValues);
    final var variableFilterDto = new InputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static OutputVariableFilterDto createBooleanOutputVariableFilter(
      final String variableName, final List<Boolean> variableValues) {
    final var data = new BooleanVariableFilterDataDto(variableName, variableValues);
    final var variableFilterDto = new OutputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static OutputVariableFilterDto createStringOutputVariableFilter(
      final String variableName, final FilterOperator operator, final String... variableValues) {
    final var data =
        new StringVariableFilterDataDto(variableName, operator, Arrays.asList(variableValues));

    final var variableFilterDto = new OutputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static OutputVariableFilterDto createNumericOutputVariableFilter(
      final String variableName,
      final VariableType variableType,
      final FilterOperator operator,
      final List<String> variableValues) {
    final var subData = new OperatorMultipleValuesFilterDataDto(operator, variableValues);
    final var data =
        new OperatorMultipleValuesVariableFilterDataDto(variableName, variableType, subData);

    final var variableFilterDto = new OutputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }

  public static OutputVariableFilterDto createFixedDateOutputVariableFilter(
      final String variableName, final OffsetDateTime startDate, final OffsetDateTime endDate) {
    final var data =
        new DateVariableFilterDataDto(variableName, new FixedDateFilterDataDto(startDate, endDate));

    final var variableFilterDto = new OutputVariableFilterDto();
    variableFilterDto.setData(data);

    return variableFilterDto;
  }
}
