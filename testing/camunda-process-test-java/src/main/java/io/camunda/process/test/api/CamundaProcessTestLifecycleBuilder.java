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
package io.camunda.process.test.api;

import io.camunda.client.api.JsonMapper;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.similarity.SemanticSimilarityConfig;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * Configures and builds a {@link CamundaProcessTestLifecycle}. Create a builder with {@link
 * CamundaProcessTestLifecycle#newBuilder()}.
 *
 * <p>Only the runtime is required. The options have the defaults of the Camunda Process Test
 * properties file and the environment variables, like in the JUnit extension.
 */
public interface CamundaProcessTestLifecycleBuilder {

  /**
   * Sets the runtime of the tests. The lifecycle starts and closes it. Create it with {@link
   * CamundaProcessTestRuntime#newBuilder()}.
   *
   * @param runtime the runtime
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder runtime(CamundaProcessTestRuntime runtime);

  /**
   * Sets the JSON mapper for the client and the assertions. By default, the mapper of the
   * assertions is not changed.
   *
   * @param jsonMapper the JSON mapper
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder jsonMapper(JsonMapper jsonMapper);

  /**
   * Sets the judge for LLM-as-a-judge assertions. By default, the judge of the properties, if one
   * is configured and the assertions don't have a judge yet. Use {@code null} to keep the judge of
   * the assertions.
   *
   * @param judgeConfig the judge configuration
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder judgeConfig(JudgeConfig judgeConfig);

  /**
   * Sets the semantic similarity for the semantic similarity assertions. By default, the semantic
   * similarity of the properties, if one is configured and the assertions don't have one yet. Use
   * {@code null} to keep the semantic similarity of the assertions.
   *
   * @param semanticSimilarityConfig the semantic similarity configuration
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder semanticSimilarityConfig(
      SemanticSimilarityConfig semanticSimilarityConfig);

  /**
   * Sets the timeout of the assertions. By default, the timeout of the properties, if one is
   * configured. Otherwise, the timeout of the assertions is not changed.
   *
   * @param assertionTimeout the timeout
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder assertionTimeout(Duration assertionTimeout);

  /**
   * Sets the interval between the checks of the assertions. By default, the interval of the
   * properties, if one is configured. Otherwise, the interval of the assertions is not changed.
   *
   * @param assertionInterval the interval
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder assertionInterval(Duration assertionInterval);

  /**
   * Sets the maximum number of results per query when the assertions read the data from the
   * runtime. The coverage has its own limit, see {@link
   * io.camunda.process.test.api.coverage.CoverageCollectorBuilder#queryPageLimit(int)}.
   *
   * @param queryPageLimit the maximum number of results per query
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder queryPageLimit(int queryPageLimit);

  /**
   * Enables or disables the reset of the runtime clock after each test case. By default, the reset
   * is enabled.
   *
   * @param enabled set {@code true} to reset the clock
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder clockResetEnabled(boolean enabled);

  /**
   * Sets how the data of the runtime is deleted after each test case. By default, all data is
   * deleted. Use {@link DataDeletionMode#NONE} if the application deploys its resources once on
   * startup.
   *
   * @param dataDeletionMode the data deletion mode
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder dataDeletionMode(DataDeletionMode dataDeletionMode);

  /**
   * Sets the collector for the process coverage. The caller decides how long the collector lives
   * and which lifecycles share it. By default, the lifecycle doesn't collect the coverage.
   *
   * @param coverageCollector the coverage collector
   * @return this builder
   * @see CoverageCollector
   */
  CamundaProcessTestLifecycleBuilder coverageCollector(CoverageCollector coverageCollector);

  /**
   * Sets where the process test result is printed. By default, it is logged.
   *
   * @param printStream the consumer of the printed text
   * @return this builder
   */
  CamundaProcessTestLifecycleBuilder printStream(Consumer<String> printStream);

  /**
   * Builds the lifecycle. The runtime is not started yet, call {@link
   * CamundaProcessTestLifecycle#start()}.
   *
   * @return the lifecycle
   * @throws IllegalStateException if the runtime is not set
   */
  CamundaProcessTestLifecycle build();
}
