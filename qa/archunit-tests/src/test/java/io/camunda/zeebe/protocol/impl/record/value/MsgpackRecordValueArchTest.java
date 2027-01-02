/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import io.camunda.archunit.DoNotIncludeTestsOrTestJars;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;

@AnalyzeClasses(
    packages = "io.camunda.zeebe.protocol.impl.record.value",
    importOptions = DoNotIncludeTestsOrTestJars.class)
final class MsgpackRecordValueArchTest {

  @ArchTest
  static final ArchRule RECORD_VALUES_SHOULD_USE_GENERATED_CODECS =
      classes()
          .that()
          .areAssignableTo(MsgpackRecordValue.class)
          .and()
          .doNotHaveModifier(JavaModifier.ABSTRACT)
          .should()
          .beAnnotatedWith("io.camunda.zeebe.msgpack.pojo.MsgpackObject");
}
