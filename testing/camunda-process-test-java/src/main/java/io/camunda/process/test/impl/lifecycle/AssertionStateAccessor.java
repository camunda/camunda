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

import io.camunda.process.test.api.CamundaAssertAwaitBehavior;
import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.similarity.SemanticSimilarityConfig;
import io.camunda.process.test.impl.assertions.CamundaDataSource;

/**
 * Access to the state of the assertions that is not public. The implementation lives in the package
 * of the assertions, so that the lifecycle doesn't need reflection to initialize or reset them.
 */
public interface AssertionStateAccessor {

  /**
   * Initializes the assertions with the data source of the current test case.
   *
   * @param dataSource the data source of the test case
   */
  void initialize(CamundaDataSource dataSource);

  /** Resets the assertions, so that they can't be used outside of a test case. */
  void reset();

  /**
   * Returns the judge of the assertions.
   *
   * @return the judge, or {@code null} if no judge is set
   */
  JudgeConfig getJudgeConfig();

  /**
   * Returns the semantic similarity of the assertions.
   *
   * @return the semantic similarity, or {@code null} if it is not set
   */
  SemanticSimilarityConfig getSemanticSimilarityConfig();

  /**
   * Returns the await behavior of the assertions on the current thread.
   *
   * @return the await behavior
   */
  CamundaAssertAwaitBehavior getAwaitBehavior();

  /**
   * Runs the invocation with the given await behavior for the assertions on the current thread.
   *
   * @param override the await behavior to use
   * @param invocation the invocation to run
   */
  void withAwaitBehaviorOverride(CamundaAssertAwaitBehavior override, Runnable invocation);
}
