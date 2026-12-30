/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Completeness guard for {@link RequiredPermissionsDriftIT}. In substance a unit test: it compares
 * lists only (no broker, no database). It is an IT only because the qa modules skip surefire; it
 * carries no tag, so it runs in the default acceptance-tests IT job.
 */
class RequiredPermissionsDriftCoverageIT {

  private static final String HOW_TO_FIX =
      "Add a recipe in "
          + RequiredPermissionsDriftRecipes.OPERATIONS_RESOURCE
          + "/<operationId>"
          + RequiredPermissionsDriftRecipes.RECIPE_SUFFIX
          + ", or a line 'operationId: reason' in "
          + RequiredPermissionsDriftRecipes.EXCLUSIONS_RESOURCE;

  @Test
  void shouldCoverEveryOperationOfTheSpec() {
    // given
    final var specOperations = RequiredPermissionsSpec.operations().keySet();
    final var recipes = RequiredPermissionsDriftRecipes.RECIPES.keySet();
    final var exclusions = RequiredPermissionsDriftRecipes.exclusions().keySet();

    // when
    final Set<String> uncovered = new TreeSet<>(specOperations);
    uncovered.removeAll(recipes);
    uncovered.removeAll(exclusions);

    // then
    assertThat(uncovered)
        .as("operations with neither a drift recipe nor an exclusion. " + HOW_TO_FIX)
        .isEmpty();
  }

  @Test
  void shouldNotKeepEntriesForOperationsTheSpecNoLongerHas() {
    // given
    final var specOperations = RequiredPermissionsSpec.operations().keySet();

    // when
    final Set<String> staleRecipes =
        new TreeSet<>(RequiredPermissionsDriftRecipes.RECIPES.keySet());
    staleRecipes.removeAll(specOperations);
    final Set<String> staleExclusions =
        new TreeSet<>(RequiredPermissionsDriftRecipes.exclusions().keySet());
    staleExclusions.removeAll(specOperations);

    // then
    assertThat(staleRecipes)
        .as("recipes for operations that are not in the spec (renamed or removed?)")
        .isEmpty();
    assertThat(staleExclusions)
        .as(
            "exclusions for operations that are not in the spec (renamed or removed?). Remove them from "
                + RequiredPermissionsDriftRecipes.EXCLUSIONS_RESOURCE)
        .isEmpty();
  }

  @Test
  void shouldNotBothTestAndExcludeAnOperation() {
    // when
    final Set<String> both = new TreeSet<>(RequiredPermissionsDriftRecipes.RECIPES.keySet());
    both.retainAll(RequiredPermissionsDriftRecipes.exclusions().keySet());

    // then
    assertThat(both)
        .as("operations with a recipe that are also excluded: drop the exclusion")
        .isEmpty();
  }
}
