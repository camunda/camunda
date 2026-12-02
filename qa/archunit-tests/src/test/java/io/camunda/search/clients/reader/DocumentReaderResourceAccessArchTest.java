/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.reader;

import static com.tngtech.archunit.lang.SimpleConditionEvent.violated;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import com.tngtech.archunit.lang.syntax.elements.GivenClassesConjunction;
import io.camunda.archunit.DoNotIncludeTestsOrTestJars;
import io.camunda.security.core.authz.ResourceAccessChecks;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Document-store (Elasticsearch/OpenSearch) reader searches and aggregations must hand the {@link
 * ResourceAccessChecks} they receive to the query executor.
 *
 * <p>{@code SearchClientBasedQueryExecutor} applies the authorization to the query centrally, but
 * only for the checks it is given. A reader that calls an executor method without checks, or with
 * {@link ResourceAccessChecks#disabled()}, reads unfiltered. Two rules, each with its own
 * allow-list:
 *
 * <ol>
 *   <li>{@link #READER_SEARCHES_MUST_HAND_CHECKS_TO_EXECUTOR}: the method calls an executor (or
 *       {@code DocumentBasedReader}) method that takes {@link ResourceAccessChecks}.
 *   <li>{@link #READER_SEARCHES_MUST_NOT_DISABLE_CHECKS}: the method never calls {@link
 *       ResourceAccessChecks#disabled()}, so it cannot swap the received checks for none.
 * </ol>
 *
 * <p>Calls are followed into the reader's own methods (helpers, overloads, lambdas). Lookups by
 * identifier (every parameter other than the {@link ResourceAccessChecks} is a scalar such as a
 * key, an id or a name) are out of scope: {@code AbstractResourceAccessController} checks the
 * fetched entity after the read. This is the document-store counterpart of {@code
 * RdbmsReaderResourceAccessArchTest}.
 */
@AnalyzeClasses(
    packages = "io.camunda.search.clients.reader",
    importOptions = DoNotIncludeTestsOrTestJars.class)
public final class DocumentReaderResourceAccessArchTest {

  /**
   * Allow-list of {@link #READER_SEARCHES_MUST_HAND_CHECKS_TO_EXECUTOR}.
   *
   * <p>Entries are {@code SimpleClassName#method}, each with a comment explaining why. Remove an
   * entry once the method hands the checks on; a stale entry fails the rule.
   */
  static final Set<String> ALLOWED_WITHOUT_EXECUTOR_HAND_OFF =
      Set.of(
          // Stub that only throws, so there is nothing to check yet.
          // TODO https://github.com/camunda/camunda/issues/66835:
          // pending to remove once case search is implemented on the document store.
          "CaseDocumentReader#search");

  /**
   * Allow-list of {@link #READER_SEARCHES_MUST_NOT_DISABLE_CHECKS}.
   *
   * <p>Entries are {@code SimpleClassName#method}, each with a comment explaining why. Remove an
   * entry once the method no longer disables the checks; a stale entry fails the rule.
   */
  static final Set<String> ALLOWED_TO_DISABLE_CHECKS = Set.of();

  @ArchTest
  static final ArchRule READER_SEARCHES_MUST_HAND_CHECKS_TO_EXECUTOR =
      readers()
          .should(
              everySearchMeets(
                  "hand the resource access checks to the query executor",
                  DocumentReaderResourceAccessArchTest::isExecutorCallTakingChecks,
                  true,
                  ALLOWED_WITHOUT_EXECUTOR_HAND_OFF,
                  "ALLOWED_WITHOUT_EXECUTOR_HAND_OFF",
                  "never hands them to the query executor. Pass resourceAccessChecks to"
                      + " getSearchExecutor().search(...) or .aggregate(...) (see"
                      + " ProcessInstanceDocumentReader#search)"))
          .because("the executor only applies the resource access checks it is given");

  @ArchTest
  static final ArchRule READER_SEARCHES_MUST_NOT_DISABLE_CHECKS =
      readers()
          .should(
              everySearchMeets(
                  "not replace the resource access checks with disabled ones",
                  DocumentReaderResourceAccessArchTest::isDisablingChecks,
                  false,
                  ALLOWED_TO_DISABLE_CHECKS,
                  "ALLOWED_TO_DISABLE_CHECKS",
                  "calls ResourceAccessChecks.disabled(), so the query runs unfiltered. Pass the"
                      + " received resourceAccessChecks on instead"))
          .because("the storage layer must apply the resource access checks it receives");

  // referenced by name: the query transformer module is only a transitive dependency here, and
  // the dependency analysis rejects compile-time use of undeclared dependencies
  private static final Set<String> EXECUTORS =
      Set.of(
          "io.camunda.search.clients.SearchClientBasedQueryExecutor",
          "io.camunda.search.clients.reader.DocumentBasedReader");

  private static GivenClassesConjunction readers() {
    return ArchRuleDefinition.classes()
        .that()
        .haveSimpleNameEndingWith("DocumentReader")
        .and()
        .areNotInterfaces();
  }

  /**
   * @param satisfiedWhenReached {@code true}: the method passes if it reaches a matching call;
   *     {@code false}: it fails if it does
   */
  private static ArchCondition<JavaClass> everySearchMeets(
      final String description,
      final Predicate<JavaMethodCall> matchingCall,
      final boolean satisfiedWhenReached,
      final Set<String> allowList,
      final String allowListName,
      final String problem) {
    return new ArchCondition<>(description + " in every search taking ResourceAccessChecks") {

      private final Set<String> usedAllowListEntries = new HashSet<>();

      @Override
      public void check(final JavaClass reader, final ConditionEvents events) {
        for (final JavaMethod method : reader.getMethods()) {
          if (!isSearchTakingResourceAccessChecks(method)
              || reachesCall(method, matchingCall) == satisfiedWhenReached) {
            continue;
          }
          final String id = reader.getSimpleName() + "#" + method.getName();
          if (allowList.contains(id)) {
            usedAllowListEntries.add(id);
            continue;
          }
          events.add(
              violated(
                  method,
                  method.getFullName()
                      + " takes ResourceAccessChecks but "
                      + problem
                      + ". If the method is legitimately exempt, add \""
                      + id
                      + "\" with a comment explaining why to "
                      + allowListName
                      + "."));
        }
      }

      @Override
      public void finish(final ConditionEvents events) {
        allowList.stream()
            .filter(id -> !usedAllowListEntries.contains(id))
            .sorted()
            .forEach(
                id ->
                    events.add(
                        violated(
                            id,
                            "Allow-list entry \""
                                + id
                                + "\" no longer matches a method that breaks the rule (fixed or"
                                + " renamed). Remove it from "
                                + allowListName
                                + ".")));
      }
    };
  }

  private static boolean isSearchTakingResourceAccessChecks(final JavaMethod method) {
    if (!method.getModifiers().contains(JavaModifier.PUBLIC)
        || method.getModifiers().contains(JavaModifier.BRIDGE)
        || method.getModifiers().contains(JavaModifier.SYNTHETIC)) {
      return false;
    }
    final var parameterTypes = method.getRawParameterTypes();
    final boolean takesResourceAccessChecks =
        parameterTypes.stream().anyMatch(t -> t.isEquivalentTo(ResourceAccessChecks.class));
    // a lookup by identifier has only scalar parameters besides the access checks; it is
    // post-filtered by AbstractResourceAccessController, so only query-shaped methods are checked
    final boolean takesQueryObject =
        parameterTypes.stream()
            .filter(t -> !t.isEquivalentTo(ResourceAccessChecks.class))
            .anyMatch(t -> !isScalar(t));
    return takesResourceAccessChecks && takesQueryObject;
  }

  private static boolean isScalar(final JavaClass type) {
    return type.isPrimitive()
        || type.isEnum()
        || type.getPackageName().equals("java.lang")
        || type.isEquivalentTo(UUID.class);
  }

  private static boolean isExecutorCallTakingChecks(final JavaMethodCall call) {
    // inherited executor helpers (DocumentBasedReader#aggregateToResult) are called on the reader
    final boolean targetsExecutor =
        EXECUTORS.contains(call.getTarget().getOwner().getName())
            || call.getTarget()
                .resolveMember()
                .filter(callee -> EXECUTORS.contains(callee.getOwner().getName()))
                .isPresent();
    return targetsExecutor
        && call.getTarget().getRawParameterTypes().stream()
            .anyMatch(t -> t.isEquivalentTo(ResourceAccessChecks.class));
  }

  private static boolean isDisablingChecks(final JavaMethodCall call) {
    return call.getTarget().getOwner().isEquivalentTo(ResourceAccessChecks.class)
        && call.getTarget().getName().equals("disabled");
  }

  /** Searches the calls of {@code start} and of the reader's own methods it reaches. */
  private static boolean reachesCall(
      final JavaMethod start, final Predicate<JavaMethodCall> matchingCall) {
    final var owner = start.getOwner();
    final var visited = new HashSet<JavaCodeUnit>();
    final var queue = new ArrayDeque<JavaCodeUnit>();
    queue.add(start);
    while (!queue.isEmpty()) {
      final var codeUnit = queue.poll();
      if (!visited.add(codeUnit)) {
        continue;
      }
      for (final JavaMethodCall call : codeUnit.getMethodCallsFromSelf()) {
        if (matchingCall.test(call)) {
          return true;
        }
        call.getTarget()
            .resolveMember()
            .filter(callee -> callee.getOwner().equals(owner))
            .ifPresent(queue::add);
      }
    }
    return false;
  }
}
