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
package io.camunda.process.test.api.testresult;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import javax.annotation.Nullable;
import org.immutables.value.Value;

/** An element instance of a process instance. */
@Value.Immutable
@JsonDeserialize(builder = ImmutableElementInstanceResult.Builder.class)
public interface ElementInstanceResult {

  /** Returns the ID of the element. */
  String getElementId();

  /** Returns the name of the element, or {@code null} if the element has no name. */
  @Nullable
  String getElementName();
}
