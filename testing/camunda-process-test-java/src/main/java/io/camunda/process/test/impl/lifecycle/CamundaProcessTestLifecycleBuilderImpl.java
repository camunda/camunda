/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.process.test.impl.lifecycle;

import io.camunda.client.api.JsonMapper;
import io.camunda.process.test.api.CamundaProcessTestLifecycle;
import io.camunda.process.test.api.CamundaProcessTestLifecycleBuilder;
import io.camunda.process.test.api.DataDeletionMode;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.similarity.SemanticSimilarityConfig;
import io.camunda.process.test.impl.judge.DefaultJudgeConfigResolver;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntimeDefaults;
import io.camunda.process.test.impl.similarity.DefaultSemanticSimilarityConfigResolver;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CamundaProcessTestLifecycleBuilderImpl implements CamundaProcessTestLifecycleBuilder {

  private static final Logger LOG = LoggerFactory.getLogger(CamundaProcessTestLifecycle.class);

  private final AssertionStateAccessor assertionState;

  private CamundaProcessTestRuntime runtime;
  private JsonMapper jsonMapper;
  // Resolved on start: a configured value, or else the existing config of the assertions, or else
  // the config of the properties.
  private Supplier<JudgeConfig> judgeConfig;
  private Supplier<SemanticSimilarityConfig> semanticSimilarityConfig;
  private Duration assertionTimeout =
      CamundaProcessTestRuntimeDefaults.ASSERTION_PROPERTIES.getAssertionTimeout().orElse(null);
  private Duration assertionInterval =
      CamundaProcessTestRuntimeDefaults.ASSERTION_PROPERTIES.getAssertionInterval().orElse(null);
  private int queryPageLimit = CamundaProcessTestRuntimeDefaults.QUERY_PAGE_LIMIT;
  private boolean clockResetEnabled = CamundaProcessTestRuntimeDefaults.CLOCK_RESET_ENABLED;
  private DataDeletionMode dataDeletionMode = CamundaProcessTestRuntimeDefaults.DATA_DELETION_MODE;
  private CoverageCollector coverageCollector;
  private Consumer<String> printStream = LOG::info;

  public CamundaProcessTestLifecycleBuilderImpl(final AssertionStateAccessor assertionState) {
    this.assertionState = assertionState;
    judgeConfig = this::resolveDefaultJudgeConfig;
    semanticSimilarityConfig = this::resolveDefaultSemanticSimilarityConfig;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl runtime(final CamundaProcessTestRuntime runtime) {
    this.runtime = runtime;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl jsonMapper(final JsonMapper jsonMapper) {
    this.jsonMapper = jsonMapper;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl judgeConfig(final JudgeConfig judgeConfig) {
    this.judgeConfig = () -> judgeConfig;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl semanticSimilarityConfig(
      final SemanticSimilarityConfig semanticSimilarityConfig) {
    this.semanticSimilarityConfig = () -> semanticSimilarityConfig;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl assertionTimeout(final Duration assertionTimeout) {
    this.assertionTimeout = assertionTimeout;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl assertionInterval(
      final Duration assertionInterval) {
    this.assertionInterval = assertionInterval;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl queryPageLimit(final int queryPageLimit) {
    this.queryPageLimit = queryPageLimit;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl clockResetEnabled(final boolean enabled) {
    clockResetEnabled = enabled;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl dataDeletionMode(
      final DataDeletionMode dataDeletionMode) {
    this.dataDeletionMode = dataDeletionMode;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl coverageCollector(
      final CoverageCollector coverageCollector) {
    this.coverageCollector = coverageCollector;
    return this;
  }

  @Override
  public CamundaProcessTestLifecycleBuilderImpl printStream(final Consumer<String> printStream) {
    this.printStream = printStream;
    return this;
  }

  private JudgeConfig resolveDefaultJudgeConfig() {
    if (assertionState.getJudgeConfig() != null) {
      return null;
    }
    return DefaultJudgeConfigResolver.resolve().orElse(null);
  }

  private SemanticSimilarityConfig resolveDefaultSemanticSimilarityConfig() {
    if (assertionState.getSemanticSimilarityConfig() != null) {
      return null;
    }
    return DefaultSemanticSimilarityConfigResolver.resolve().orElse(null);
  }

  @Override
  public CamundaProcessTestLifecycleImpl build() {
    if (runtime == null) {
      throw new IllegalStateException(
          "The runtime is not set. Set it with the 'runtime' method of the lifecycle builder.");
    }
    return new CamundaProcessTestLifecycleImpl(
        runtime,
        assertionState,
        jsonMapper,
        judgeConfig,
        semanticSimilarityConfig,
        assertionTimeout,
        assertionInterval,
        queryPageLimit,
        clockResetEnabled,
        dataDeletionMode,
        coverageCollector,
        printStream);
  }
}
