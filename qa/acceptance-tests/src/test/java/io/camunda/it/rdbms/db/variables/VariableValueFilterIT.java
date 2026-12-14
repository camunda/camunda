/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.variables;

import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.generateRandomString;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.nextStringId;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.resourceAccessChecksFromTenantIds;
import static io.camunda.it.rdbms.db.fixtures.VariableFixtures.createAndSaveVariable;
import static io.camunda.it.rdbms.db.fixtures.VariableFixtures.prepareRandomVariables;
import static io.camunda.it.rdbms.db.fixtures.VariableFixtures.prepareRandomVariablesAndReturnOne;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.RdbmsService;
import io.camunda.db.rdbms.write.domain.VariableDbModel;
import io.camunda.it.rdbms.db.fixtures.VariableFixtures;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.VariableFilter;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.query.VariableQuery;
import io.camunda.search.sort.VariableSort;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class VariableValueFilterIT {

  @TestTemplate
  public void shouldFindVariableWithNameFilter(final CamundaRdbmsTestApplication testApplication) {
    // given 20 random variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariables(testApplication);

    // and one variable with a specific name
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // when we search for it, then we should find one
    searchAndAssertVariableValueFilters(
        testApplication.getRdbmsService(), randomizedVariable, varName, null);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndEqValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final String valueForOne = "value-42000";
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, valueForOne);

    // and an eq value filter
    final Operation<String> operation = Operation.eq(valueForOne);

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(
        rdbmsService, randomizedVariable, randomizedVariable.name(), operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndLikeValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, "someName", "variable-42-value");

    // and a like value filter
    final Operation<String> operation = Operation.like("*able-42-v?l*");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(
        rdbmsService, randomizedVariable, randomizedVariable.name(), operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndLikeIgnoreCaseValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables, the matching one stored with mixed case
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, "someName", "Variable-42-Value");

    // and a lower-case pattern, which a case-sensitive LIKE would not match
    final Operation<String> operation = Operation.likeIgnoreCase("*able-42-v?l*");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(
        rdbmsService, randomizedVariable, randomizedVariable.name(), operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndEqNumberValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "42000");

    // and an eq value filter
    final Operation<String> operation = Operation.eq("42000");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(
        rdbmsService, randomizedVariable, randomizedVariable.name(), operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndEqWholeNumberStoredAsDouble(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "42000.0");

    // and
    final Operation<String> operation = Operation.eq("42000");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndNeqWholeNumberStoredAsDouble(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariables(testApplication);
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("42000.0"));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // and
    final Operation<String> operation = Operation.neq("99999");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndInWholeNumberStoredAsDouble(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "42000.0");

    // and
    final Operation<String> operation = Operation.in("42000", "50000");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndInBooleanValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "true");

    // and
    final Operation<String> operation = Operation.in("true", "false");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  // NOT_IN matches broadly by design, so a single variable plus an unrelated exclusion list
  // can't tell a correct NOT_IN predicate from one that's silently a no-op: with nothing else
  // sharing its name, the lone variable would be "found" either way. Each of these instead pairs
  // an excluded value with a kept value under the same name, so a no-op predicate would wrongly
  // return both and fail the "exactly one match" assertion.

  @TestTemplate
  public void shouldExcludeVariableWithNameAndNotInValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given two variables sharing a name, one holding an excluded value and one not
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel excludedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("excluded-value"));
    createAndSaveVariable(rdbmsService, excludedVariable);
    final VariableDbModel keptVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("kept-value"));
    createAndSaveVariable(rdbmsService, keptVariable);

    // and a notIn filter excluding the first variable's value
    final Operation<String> operation = Operation.notIn("excluded-value");

    // when only the non-excluded variable is returned
    searchAndAssertVariableValueFilter(rdbmsService, keptVariable, varName, operation);
  }

  @TestTemplate
  public void shouldExcludeVariableWithNameAndNotInWholeNumberStoredAsDouble(
      final CamundaRdbmsTestApplication testApplication) {
    // given two variables sharing a name, one holding an excluded value and one not
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel excludedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("42000.0"));
    createAndSaveVariable(rdbmsService, excludedVariable);
    final VariableDbModel keptVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("99999.0"));
    createAndSaveVariable(rdbmsService, keptVariable);

    // and a notIn filter excluding the first variable's value
    final Operation<String> operation = Operation.notIn("42000");

    // when only the non-excluded variable is returned
    searchAndAssertVariableValueFilter(rdbmsService, keptVariable, varName, operation);
  }

  @TestTemplate
  public void shouldExcludeVariableWithNameAndNotInBooleanValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given two variables sharing a name, one holding an excluded value and one not
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel excludedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("true"));
    createAndSaveVariable(rdbmsService, excludedVariable);
    final VariableDbModel keptVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("false"));
    createAndSaveVariable(rdbmsService, keptVariable);

    // and a notIn filter excluding the first variable's value
    final Operation<String> operation = Operation.notIn("true");

    // when only the non-excluded variable is returned
    searchAndAssertVariableValueFilter(rdbmsService, keptVariable, varName, operation);
  }

  @TestTemplate
  public void shouldExcludeVariableWithNameAndNotInNullValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given two variables sharing a name, one holding a null value and one holding a real value
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel excludedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("null"));
    createAndSaveVariable(rdbmsService, excludedVariable);
    final VariableDbModel keptVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("some-value"));
    createAndSaveVariable(rdbmsService, keptVariable);

    // and a notIn filter excluding null values
    final Operation<String> operation = Operation.notIn("null");

    // when only the non-null variable is returned
    searchAndAssertVariableValueFilter(rdbmsService, keptVariable, varName, operation);
  }

  // A numeric notIn is stored as LONG_VALUE/DOUBLE_VALUE predicates, which are SQL NULL for
  // any sibling of a different type. NOT IN against a NULL column evaluates to UNKNOWN rather
  // than TRUE, so without an explicit NULL allowance those siblings are silently dropped even
  // though they trivially aren't "in" a list of numbers at all.

  @TestTemplate
  public void shouldExcludeVariableWithNameAndNotInWholeNumberKeepsNonNumericSibling(
      final CamundaRdbmsTestApplication testApplication) {
    // given two variables sharing a name, one holding an excluded whole number and one holding
    // an unrelated string value
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel excludedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("42000"));
    createAndSaveVariable(rdbmsService, excludedVariable);
    final VariableDbModel keptVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("some-string-value"));
    createAndSaveVariable(rdbmsService, keptVariable);

    // and a notIn filter excluding the whole number
    final Operation<String> operation = Operation.notIn("42000");

    // when only the non-numeric variable is returned
    searchAndAssertVariableValueFilter(rdbmsService, keptVariable, varName, operation);
  }

  @TestTemplate
  public void shouldExcludeVariableWithNameAndNotInDecimalNumberKeepsNonNumericSibling(
      final CamundaRdbmsTestApplication testApplication) {
    // given two variables sharing a name, one holding an excluded decimal number and one holding
    // an unrelated string value
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel excludedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("42000.5"));
    createAndSaveVariable(rdbmsService, excludedVariable);
    final VariableDbModel keptVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("some-string-value"));
    createAndSaveVariable(rdbmsService, keptVariable);

    // and a notIn filter excluding the decimal number
    final Operation<String> operation = Operation.notIn("42000.5");

    // when only the non-numeric variable is returned
    searchAndAssertVariableValueFilter(rdbmsService, keptVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndEqNullValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariables(testApplication);

    // and
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("null"));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // and
    final Operation<String> operation = Operation.eq("null");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndNeqNullValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariables(testApplication);
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("some-value"));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // and
    final Operation<String> operation = Operation.neq("null");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndInNullValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariables(testApplication);
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName).value("null"));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // and
    final Operation<String> operation = Operation.in("null");

    // when
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndEqBooleanValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "true");

    // and an eq value filter
    final Operation<String> operation = Operation.eq("true");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(
        rdbmsService, randomizedVariable, randomizedVariable.name(), operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndNeqValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 20 random variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariables(testApplication);

    // and one variable with a specific name
    final String varName = "var-name-" + nextStringId();
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name(varName));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // and a neq value filter
    final Operation<String> operation = Operation.neq("DEFINITELY NOT");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndGtValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "42000");

    // and a gt value filter
    final Operation<String> operation = Operation.gt("40000");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndGteValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "42000");

    // and a gte value filter
    final Operation<String> operation = Operation.gte("42000");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndLtValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "-42000");

    // and a lt value filter
    final Operation<String> operation = Operation.lt("-40000");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndLteValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "-42000");

    // and a lte value filter
    final Operation<String> operation = Operation.lte("-42000");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithNameAndLtValueDouble(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    final var randomizedVariable =
        prepareRandomVariablesAndReturnOne(testApplication, varName, "-4200.1234");

    // and a lt value filter
    final Operation<String> operation = Operation.lt("-4200.123");

    // when we search for it, we should find one
    searchAndAssertVariableValueFilter(rdbmsService, randomizedVariable, varName, operation);
  }

  @TestTemplate
  public void shouldFindVariableWithMultipleNamesFilter(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final var randomizedVariable = prepareRandomVariablesAndReturnOne(testApplication);

    // and two name filters
    final var variableFilter =
        new VariableFilter.Builder()
            .scopeKeys(randomizedVariable.scopeKey())
            .names(randomizedVariable.name(), "not there")
            .build();

    // when we search for it, we should find one
    final var searchResult =
        rdbmsService
            .getVariableReader()
            .search(
                new VariableQuery(
                    variableFilter,
                    VariableSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(5))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertThat(searchResult.items().getFirst().variableKey())
        .isEqualTo(randomizedVariable.variableKey());
    assertThat(searchResult.items().getFirst().name()).isEqualTo(randomizedVariable.name());
  }

  @TestTemplate
  public void shouldFindVariableWithMultipleNamesAndValuesFilter(
      final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    prepareRandomVariablesAndReturnOne(testApplication);
    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.name("unique-name" + generateRandomString(10)));
    createAndSaveVariable(rdbmsService, randomizedVariable);

    // and two name with value filters
    final var variableFilter =
        new VariableFilter.Builder()
            .names(randomizedVariable.name(), "not there")
            .values(randomizedVariable.value())
            .build();

    // when we search for it, we should find one
    final var searchResult =
        rdbmsService
            .getVariableReader()
            .search(
                new VariableQuery(
                    variableFilter,
                    VariableSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(5))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertThat(searchResult.items().getFirst().variableKey())
        .isEqualTo(randomizedVariable.variableKey());
    assertThat(searchResult.items().getFirst().name()).isEqualTo(randomizedVariable.name());
  }

  @TestTemplate
  public void shouldTransformAnyWildcard(final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var variableName = "transformAnyVariable";
    final var variableValue = "transformAnyValue";
    prepareRandomVariablesAndReturnOne(testApplication, variableName + "X", variableValue + "X123");
    prepareRandomVariablesAndReturnOne(testApplication, variableName + "Y", variableValue + "Y456");

    // when
    final var actual =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b -> b.filter(f -> f.valueOperations(Operation.like(variableValue + "*")))));

    // then
    assertThat(actual.total()).isEqualTo(2);
    assertThat(actual.items()).hasSize(2);
    for (final VariableEntity item : actual.items()) {
      assertThat(item.name()).startsWith(variableName);
      assertThat(item.value()).startsWith(variableValue);
    }
  }

  @TestTemplate
  public void shouldTransformSingleWildcard(final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var variableName = "transformSingleVariable";
    final var variableValue = "transformSingleValue";
    prepareRandomVariablesAndReturnOne(testApplication, variableName + "X", variableValue + "X");
    prepareRandomVariablesAndReturnOne(testApplication, variableName + "Y", variableValue + "Y");

    // when
    final var actual =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b -> b.filter(f -> f.valueOperations(Operation.like(variableValue + "?")))));

    // then
    assertThat(actual.total()).isEqualTo(2);
    assertThat(actual.items()).hasSize(2);
    for (final VariableEntity item : actual.items()) {
      assertThat(item.name()).startsWith(variableName);
      assertThat(item.value()).startsWith(variableValue);
    }
  }

  @TestTemplate
  public void shouldIgnoreEscapedSQLAnyWildcard(final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var variableName = "ignoreAnyVariableX";
    final var variableValue = "ignoreAnyValue%X";
    prepareRandomVariablesAndReturnOne(testApplication, variableName, variableValue);
    prepareRandomVariablesAndReturnOne(testApplication, variableName, "ignoreAnyValueXX");

    // when
    final var actual =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b -> b.filter(f -> f.valueOperations(Operation.like("ignoreAnyValue\\%X")))));

    // then
    assertThat(actual.total()).isEqualTo(1);
    assertThat(actual.items()).hasSize(1);
    assertThat(actual.items().getFirst().name()).isEqualTo(variableName);
    assertThat(actual.items().getFirst().value()).isEqualTo(variableValue);
  }

  @TestTemplate
  public void shouldIgnoreEscapedSQLSingleWildcard(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var variableName = "ignoreSingleVariableX";
    final var variableValue = "ignoreSingleValue_X";
    prepareRandomVariablesAndReturnOne(testApplication, variableName, variableValue);
    prepareRandomVariablesAndReturnOne(testApplication, variableName, "ignoreSingleValueXX");

    // when
    final var actual =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b ->
                        b.filter(f -> f.valueOperations(Operation.like("ignoreSingleValue\\_X")))));

    // then
    assertThat(actual.total()).isEqualTo(1);
    assertThat(actual.items()).hasSize(1);
    assertThat(actual.items().getFirst().name()).isEqualTo(variableName);
    assertThat(actual.items().getFirst().value()).isEqualTo(variableValue);
  }

  @TestTemplate
  public void shouldUnescapeESAnyWildcard(final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    prepareRandomVariablesAndReturnOne(testApplication, varName, "value*any%wildcards1");
    prepareRandomVariablesAndReturnOne(testApplication, varName, "value*any%wildcards2");

    // when
    final var actual =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b -> b.filter(f -> f.valueOperations(Operation.like("value\\*any\\%*")))));

    // then
    assertThat(actual.total()).isEqualTo(2);
    assertThat(actual.items()).hasSize(2);
    assertThat(actual.items()).extracting("name").containsExactly(varName, varName);
    assertThat(actual.items())
        .extracting("value")
        .containsExactly("value*any%wildcards1", "value*any%wildcards2");
  }

  @TestTemplate
  public void shouldUnescapeESSingleWildcard(final CamundaRdbmsTestApplication testApplication) {
    // given 21 variables
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String varName = "var-name-" + nextStringId();
    prepareRandomVariablesAndReturnOne(testApplication, varName, "value?single_wildcards1");
    prepareRandomVariablesAndReturnOne(testApplication, varName, "value?single_wildcards2");

    // when
    final var actual =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b ->
                        b.filter(
                            f ->
                                f.valueOperations(Operation.like("value\\?single\\_wildcards?")))));

    // then
    assertThat(actual.total()).isEqualTo(2);
    assertThat(actual.items()).hasSize(2);
    assertThat(actual.items()).extracting("name").containsExactly(varName, varName);
    assertThat(actual.items())
        .extracting("value")
        .containsExactly("value?single_wildcards1", "value?single_wildcards2");
  }

  // A truncated variable stores its preview in VAR_VALUE and the original in VAR_FULL_VALUE, so a
  // like filter has to check both columns. Placing the marker beyond the preview size makes only
  // the VAR_FULL_VALUE branch match, which is the branch that must stay scoped by the other
  // predicates of the query.

  @TestTemplate
  public void shouldApplyTenantCheckWhenLikeMatchesTruncatedValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given two truncated variables in different tenants, both matching the like filter
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String marker = nextStringId();
    final VariableDbModel authorizedVariable =
        VariableFixtures.createRandomized(
            b -> b.tenantId(nextStringId()).value(generateRandomString(9000, marker)));
    createAndSaveVariable(rdbmsService, authorizedVariable);
    final VariableDbModel otherTenantVariable =
        VariableFixtures.createRandomized(
            b -> b.tenantId(nextStringId()).value(generateRandomString(9000, marker)));
    createAndSaveVariable(rdbmsService, otherTenantVariable);

    // when searching as a user that is only authorized for the first tenant
    final var searchResult =
        rdbmsService
            .getVariableReader()
            .search(
                VariableQuery.of(
                    b -> b.filter(f -> f.valueOperations(Operation.like("*" + marker)))),
                resourceAccessChecksFromTenantIds(authorizedVariable.tenantId()));

    // then only the variable of the authorized tenant is returned
    assertThat(searchResult.items())
        .extracting(VariableEntity::variableKey)
        .containsExactly(authorizedVariable.variableKey());
    assertThat(searchResult.total()).isEqualTo(1);
  }

  @TestTemplate
  public void shouldApplyNameFilterWhenLikeMatchesTruncatedValue(
      final CamundaRdbmsTestApplication testApplication) {
    // given two truncated variables with different names, both matching the like filter
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String marker = nextStringId();
    final VariableDbModel matchingVariable =
        VariableFixtures.createRandomized(
            b -> b.name("var-name-" + nextStringId()).value(generateRandomString(9000, marker)));
    createAndSaveVariable(rdbmsService, matchingVariable);
    createAndSaveVariable(
        rdbmsService,
        VariableFixtures.createRandomized(
            b -> b.name("var-name-" + nextStringId()).value(generateRandomString(9000, marker))));

    // when searching by the first variable's name and the like filter
    // then only the variable with that name is returned
    searchAndAssertVariableValueFilter(
        rdbmsService, matchingVariable, matchingVariable.name(), Operation.like("*" + marker));
  }

  private static void searchAndAssertVariableValueFilter(
      final RdbmsService rdbmsService,
      final VariableDbModel variableDbModel,
      final String variableName,
      final Operation<String> operation) {
    searchAndAssertVariableValueFilters(
        rdbmsService, variableDbModel, variableName, List.of(operation));
  }

  private static void searchAndAssertVariableValueFilters(
      final RdbmsService rdbmsService,
      final VariableDbModel variableDbModel,
      final String variableName,
      final List<Operation<String>> operations) {

    final var builder = new VariableFilter.Builder().names(variableName);
    if (operations != null) {
      builder.valueOperations(operations).build();
    }

    final var searchResult =
        rdbmsService
            .getVariableReader()
            .search(
                new VariableQuery(
                    builder.build(),
                    VariableSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(5))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertThat(searchResult.items().getFirst().variableKey())
        .isEqualTo(variableDbModel.variableKey());
    assertThat(searchResult.items().getFirst().name()).isEqualTo(variableDbModel.name());
  }
}
