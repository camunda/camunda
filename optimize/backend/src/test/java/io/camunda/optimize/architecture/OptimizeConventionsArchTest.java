/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING;
import static com.tngtech.archunit.library.freeze.FreezingArchRule.freeze;

import com.tngtech.archunit.ArchConfiguration;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;

/**
 * Optimize code conventions that can be checked on the compiled classes.
 *
 * <p>Every rule is frozen: the violations that existed when the rule was added are recorded in
 * {@code src/test/resources/archunit-store} and tolerated, a new one fails the build. Fixing an old
 * violation shrinks the store; commit that change. To add a rule, run this test once with {@code
 * -Darchunit.freeze.store.default.allowStoreCreation=true} and commit the new store file.
 *
 * <p>Conventions that only show in source code (for example a hand-written null-or-empty check) are
 * checked on changed lines by {@code optimize/scripts/harness/conventions.mjs}.
 */
class OptimizeConventionsArchTest {

  private static final String ROOT = "io.camunda.optimize";
  private static final String[] DATABASE_SPECIFIC = {
    ROOT + ".service.db.es..", ROOT + ".service.db.os.."
  };
  private static final String[] DATABASE_CLIENTS = {
    "co.elastic.clients..", "org.elasticsearch..", "org.opensearch.."
  };

  private static JavaClasses classes;

  @BeforeAll
  static void importClasses() {
    ArchConfiguration.get().setProperty("freeze.store.default.path", violationStore().toString());
    classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_JARS)
            .importPackages(ROOT);
  }

  // Dependency direction (the D of SOLID): endpoints -> services -> database interfaces

  @Test
  void shouldKeepRestLayerAwayFromTheDatabase() {
    check(
        noClasses()
            .that()
            .resideInAPackage(ROOT + ".rest..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(concat(DATABASE_SPECIFIC, DATABASE_CLIENTS))
            .because("a RestService validates input and calls services, it never queries"));
  }

  @Test
  void shouldNotLetServicesDependOnTheRestLayer() {
    check(
        noClasses()
            .that()
            .resideInAPackage(ROOT + ".service..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage(ROOT + ".rest..")
            .because("dependencies point from the endpoints to the services, not back"));
  }

  @Test
  void shouldOnlyUseDatabaseSpecificClassesInsideTheDatabaseLayer() {
    check(
        noClasses()
            .that()
            .resideOutsideOfPackage(ROOT + ".service.db..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(DATABASE_SPECIFIC)
            .because("services depend on the database-agnostic interface, never on *ES or *OS"));
  }

  @Test
  void shouldKeepElasticsearchAndOpenSearchImplementationsApart() {
    check(
        noClasses()
            .that()
            .resideInAPackage(ROOT + ".service.db.es..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage(ROOT + ".service.db.os..")
            .because("only one of the two databases is on at runtime"));
    check(
        noClasses()
            .that()
            .resideInAPackage(ROOT + ".service.db.os..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage(ROOT + ".service.db.es..")
            .because("only one of the two databases is on at runtime"));
  }

  // Immutability

  @Test
  void shouldKeepSpringBeansStateless() {
    check(
        fields()
            .that()
            .areDeclaredInClassesThat()
            .areMetaAnnotatedWith(Component.class)
            .and()
            .areNotStatic()
            .should()
            .beFinal()
            .because("a bean is shared between threads: collaborators come in by constructor"));
  }

  @Test
  void shouldNotAddSettersToDtos() {
    check(
        noMethods()
            .that()
            .areDeclaredInClassesThat()
            .resideInAPackage(ROOT + ".dto..")
            .and()
            .haveNameMatching("set[A-Z].*")
            .should()
            .bePublic()
            .because("a new DTO is a record or has final fields"));
  }

  @Test
  void shouldNotExposeMutableFields() {
    check(
        fields()
            .that()
            .areNotFinal()
            .should()
            .bePrivate()
            .because("state changes go through a method of the class that owns the state"));
  }

  // Coding preferences

  @Test
  void shouldInjectByConstructor() {
    check(NO_CLASSES_SHOULD_USE_FIELD_INJECTION);
  }

  @Test
  void shouldLogThroughSlf4j() {
    check(NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS);
    check(NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING);
  }

  @Test
  void shouldThrowSpecificExceptions() {
    check(NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS);
  }

  /**
   * The store lives in the source tree so that it is versioned. Maven runs tests from {@code
   * target/} and Gradle from the module directory, so it is looked up from the working directory
   * upwards.
   */
  private static Path violationStore() {
    final Path store = Path.of("src", "test", "resources", "archunit-store");
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null) {
      if (Files.isDirectory(dir.resolve(store))) {
        return dir.resolve(store);
      }
      dir = dir.getParent();
    }
    throw new IllegalStateException("No " + store + " above " + Path.of("").toAbsolutePath());
  }

  private static void check(final ArchRule rule) {
    freeze(rule).check(classes);
  }

  private static String[] concat(final String[] first, final String[] second) {
    final String[] all = new String[first.length + second.length];
    System.arraycopy(first, 0, all, 0, first.length);
    System.arraycopy(second, 0, all, first.length, second.length);
    return all;
  }
}
