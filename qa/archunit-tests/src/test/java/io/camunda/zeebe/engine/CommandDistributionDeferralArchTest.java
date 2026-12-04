/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine;

import static com.tngtech.archunit.lang.SimpleConditionEvent.violated;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.codeUnits;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Guards that a receiving processor defers its distribution completion before acknowledging: the
 * acknowledgement reads the deferral when it is called, so an acknowledgement sent before the
 * deferral, with none after it, is a plain one and the distribution completes early.
 *
 * <p>Limits: line order approximates execution order, and calls through helper methods aren't seen.
 */
@AnalyzeClasses(
    packages = "io.camunda.zeebe.engine",
    importOptions = ImportOption.DoNotIncludeTests.class)
public final class CommandDistributionDeferralArchTest {

  // no production processor defers yet
  @ArchTest
  static final ArchRule DEFER_COMPLETION_BEFORE_ACKNOWLEDGING =
      deferCompletionBeforeAcknowledgingRule().allowEmptyShould(true);

  @Test
  void shouldAcceptDeferringBeforeAcknowledging() {
    // given
    final var classes =
        new ClassFileImporter()
            .importClasses(DefersThenAcknowledges.class, AcknowledgesEarlyWhenDone.class);

    // when
    final var check = assertThatCode(() -> deferCompletionBeforeAcknowledgingRule().check(classes));

    // then
    check.doesNotThrowAnyException();
  }

  @Test
  void shouldRejectDeferringAfterAcknowledging() {
    // given
    final var classes = new ClassFileImporter().importClasses(AcknowledgesThenDefers.class);

    // when
    final var check =
        assertThatThrownBy(() -> deferCompletionBeforeAcknowledgingRule().check(classes));

    // then
    check.isInstanceOf(AssertionError.class).hasMessageContaining("AcknowledgesThenDefers.process");
  }

  private static ArchRule deferCompletionBeforeAcknowledgingRule() {
    return codeUnits()
        .that(callDeferCompletion())
        .should(acknowledgeAfterEachDeferCompletion())
        .because(
            "acknowledgeCommand reads the deferral when it is called, so an acknowledgement"
                + " before the deferral is a plain one and the distribution completes early");
  }

  private static DescribedPredicate<JavaCodeUnit> callDeferCompletion() {
    return DescribedPredicate.describe(
        "call CommandDistributionBehavior.deferCompletion",
        codeUnit ->
            !lineNumbers(codeUnit, call -> isBehaviorCall(call, "deferCompletion")).isEmpty());
  }

  private static ArchCondition<JavaCodeUnit> acknowledgeAfterEachDeferCompletion() {
    return new ArchCondition<>("call acknowledgeCommand after each deferCompletion") {
      @Override
      public void check(final JavaCodeUnit codeUnit, final ConditionEvents events) {
        final var lastDefer =
            lineNumbers(codeUnit, call -> isBehaviorCall(call, "deferCompletion")).stream()
                .max(Integer::compare)
                .orElseThrow();
        final var lastAcknowledge =
            lineNumbers(codeUnit, call -> isBehaviorCall(call, "acknowledgeCommand")).stream()
                .max(Integer::compare);
        if (lastAcknowledge.isEmpty() || lastAcknowledge.get() < lastDefer) {
          events.add(
              violated(
                  codeUnit,
                  "%s calls deferCompletion in line %d without calling acknowledgeCommand after it"
                      .formatted(codeUnit.getFullName(), lastDefer)));
        }
      }
    };
  }

  private static List<Integer> lineNumbers(
      final JavaCodeUnit codeUnit, final Predicate<JavaMethodCall> calls) {
    return codeUnit.getMethodCallsFromSelf().stream()
        .filter(calls)
        .map(JavaMethodCall::getLineNumber)
        .toList();
  }

  /** Excludes the builder's deferCompletion, as its owner is the builder. */
  private static boolean isBehaviorCall(final JavaMethodCall call, final String methodName) {
    return call.getTarget().getOwner().isEquivalentTo(CommandDistributionBehavior.class)
        && call.getTarget().getName().equals(methodName);
  }

  private static final class DefersThenAcknowledges {
    void process(
        final CommandDistributionBehavior behavior, final TypedRecord<UnifiedRecordValue> command) {
      behavior.deferCompletion(command, 1L);
      behavior.acknowledgeCommand(command);
    }
  }

  private static final class AcknowledgesEarlyWhenDone {
    void process(
        final CommandDistributionBehavior behavior,
        final TypedRecord<UnifiedRecordValue> command,
        final boolean done) {
      if (done) {
        behavior.acknowledgeCommand(command);
        return;
      }
      behavior.deferCompletion(command, 1L);
      behavior.acknowledgeCommand(command);
    }
  }

  private static final class AcknowledgesThenDefers {
    void process(
        final CommandDistributionBehavior behavior, final TypedRecord<UnifiedRecordValue> command) {
      behavior.acknowledgeCommand(command);
      behavior.deferCompletion(command, 1L);
    }
  }
}
