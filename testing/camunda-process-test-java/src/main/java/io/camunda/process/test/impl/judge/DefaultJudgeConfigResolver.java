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
package io.camunda.process.test.impl.judge;

import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntimeDefaults;
import io.camunda.process.test.impl.runtime.properties.JudgeProperties;
import java.util.Optional;

/**
 * Resolves the {@link JudgeConfig} from the Camunda Process Test properties file and the
 * environment variables, using the {@code ChatModelAdapterProvider} on the classpath.
 */
public final class DefaultJudgeConfigResolver {

  private DefaultJudgeConfigResolver() {}

  /**
   * Returns the judge config of the properties, or an empty optional if no provider is configured
   * or no provider is available.
   */
  public static Optional<JudgeConfig> resolve() {
    final JudgeProperties properties = CamundaProcessTestRuntimeDefaults.JUDGE_PROPERTIES;
    if (!properties.hasProviderConfigured()) {
      return Optional.empty();
    }

    return ChatModelAdapterResolver.resolve(properties.toProviderConfig())
        .map(
            adapter ->
                JudgeConfig.of(adapter, properties.getThreshold(), properties.getCustomPrompt())
                    .withAttachDocuments(properties.isAttachDocuments()));
  }
}
