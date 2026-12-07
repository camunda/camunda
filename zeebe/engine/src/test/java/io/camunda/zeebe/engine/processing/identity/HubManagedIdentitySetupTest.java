/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.identity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.EngineRule.ResetRecordingExporterTestWatcherMode;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.intent.IdentitySetupIntent;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import org.junit.Rule;
import org.junit.Test;

/**
 * The Hub flag reaches the engine of a physical tenant and decides whether identity setup runs.
 * That nothing is set up while Hub manages the tenant is covered by {@code
 * IdentitySetupInitializerTest}, which does not depend on timing.
 */
public final class HubManagedIdentitySetupTest {

  // reset before the engine starts, so no record of a startup identity setup can be lost
  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withResetRecordingExporterTestWatcherMode(
              ResetRecordingExporterTestWatcherMode.ONLY_BEFORE_AND_AFTER_ALL_TESTS)
          .withEngineConfig(
              config ->
                  config
                      .setEnableIdentitySetup(true)
                      .setHubManaged(true)
                      .setHubTarget("hub-target"));

  @Test
  public void shouldSetUpIdentityOnceTheFlagIsTurnedOff() {
    // given
    deployProcess();
    engine.stop();

    // when
    engine.withEngineConfig(config -> config.setHubManaged(false));
    engine.start();

    // then
    assertThat(RecordingExporter.identitySetupRecords(IdentitySetupIntent.INITIALIZED).exists())
        .isTrue();
  }

  private void deployProcess() {
    engine
        .deployment()
        .withXmlResource(Bpmn.createExecutableProcess("process").startEvent().endEvent().done())
        .deploy();
  }
}
