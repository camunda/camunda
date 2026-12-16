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

import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.similarity.SemanticSimilarityConfig;
import io.camunda.process.test.impl.assertions.CamundaDataSource;
import io.camunda.process.test.impl.lifecycle.AssertionStateAccessor;

/** Gives the lifecycle access to the package-private state of {@link CamundaAssert}. */
final class CamundaAssertStateAccessor implements AssertionStateAccessor {

  @Override
  public void initialize(final CamundaDataSource dataSource) {
    CamundaAssert.initialize(dataSource);
  }

  @Override
  public void reset() {
    CamundaAssert.reset();
  }

  @Override
  public JudgeConfig getJudgeConfig() {
    return CamundaAssert.getJudgeConfig();
  }

  @Override
  public SemanticSimilarityConfig getSemanticSimilarityConfig() {
    return CamundaAssert.getSemanticSimilarityConfig();
  }

  @Override
  public CamundaAssertAwaitBehavior getAwaitBehavior() {
    return CamundaAssert.getAwaitBehavior();
  }

  @Override
  public void withAwaitBehaviorOverride(
      final CamundaAssertAwaitBehavior override, final Runnable invocation) {
    CamundaAssert.withAwaitBehaviorOverride(override, invocation);
  }
}
