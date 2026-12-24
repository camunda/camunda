/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.engine.api.EngineDependencies;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.engine.processing.streamprocessor.ProbeNotifier;
import io.camunda.zeebe.util.FeatureFlags;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@NullMarked
final class DefaultEngineFactoryTest {

  @ParameterizedTest(name = "versionCheckRestrictionEnabled={0}")
  @ValueSource(booleans = {true, false})
  void shouldGiveTheEngineTheTrackersSupportedBehaviorAndTheVersionCheckFlag(
      final boolean versionCheckRestrictionEnabled) {
    // given
    final var tracker = mock(ClusterBehaviorTracker.class);
    when(tracker.supported())
        .thenReturn(ClusterBehavior.ofOrdinals(new SemanticVersion(8, 11, 0, null, null), 0, 2));
    when(tracker.enabled())
        .thenReturn(ClusterBehavior.ofOrdinals(new SemanticVersion(8, 10, 0, null, null), 0));
    final var dependencies =
        new EngineDependencies(
            1,
            FeatureFlags.createDefaultForTests(),
            JobStreamer.noop(),
            ProbeNotifier.noop(),
            mock(SearchClientsProxy.class),
            mock(BrokerRequestAuthorizationConverter.class),
            new SecretStoreRegistry(Map.of()),
            tracker,
            FanoutFactories.NOT_CONNECTED);

    // when
    final var engine =
        (Engine)
            new DefaultEngineFactory()
                .createEngine(
                    dependencies,
                    new EngineConfiguration()
                        .setVersionCheckRestrictionEnabled(versionCheckRestrictionEnabled),
                    EngineSecurityConfigurations.defaultConfig());

    // then
    final var softly = new SoftAssertions();
    softly
        .assertThat(engine.supportedClusterBehavior())
        .describedAs("the binary's fixed support, not the broker's enabled view")
        .isEqualTo(ClusterBehavior.ofOrdinals(new SemanticVersion(8, 11, 0, null, null), 0, 2));
    softly
        .assertThat(engine.isVersionCheckRestrictionEnabled())
        .describedAs("the version check flag from the engine configuration")
        .isEqualTo(versionCheckRestrictionEnabled);
    softly.assertAll();
  }
}
