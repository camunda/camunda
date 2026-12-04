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
package io.camunda.process.test.impl.similarity;

import io.camunda.process.test.api.similarity.SemanticSimilarityConfig;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntimeDefaults;
import io.camunda.process.test.impl.runtime.properties.SemanticSimilarityProperties;
import java.util.Optional;

/**
 * Resolves the {@link SemanticSimilarityConfig} from the Camunda Process Test properties file and
 * the environment variables, using the {@code EmbeddingModelAdapterProvider} on the classpath.
 */
public final class DefaultSemanticSimilarityConfigResolver {

  private DefaultSemanticSimilarityConfigResolver() {}

  /**
   * Returns the semantic similarity config of the properties, or an empty optional if no provider
   * is configured or no provider is available.
   */
  public static Optional<SemanticSimilarityConfig> resolve() {
    final SemanticSimilarityProperties properties =
        CamundaProcessTestRuntimeDefaults.SEMANTIC_SIMILARITY_PROPERTIES;
    if (!properties.hasProviderConfigured()) {
      return Optional.empty();
    }

    return EmbeddingModelAdapterResolver.resolve(properties.toProviderConfig())
        .map(
            adapter -> {
              final SemanticSimilarityConfig config =
                  SemanticSimilarityConfig.of(adapter, properties.getThreshold());
              return properties.isDefaultPreprocessorsEnabled()
                  ? config
                  : config.withoutPreprocessors();
            });
  }
}
