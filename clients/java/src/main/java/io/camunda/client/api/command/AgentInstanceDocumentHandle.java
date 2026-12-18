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
package io.camunda.client.api.command;

import java.util.Objects;

/**
 * The handle that stands for a Camunda document in the conversation of an agent. {@code type} names
 * the scheme of the identifier, and {@code id} identifies the document in that scheme.
 */
public final class AgentInstanceDocumentHandle {
  private final String type;
  private final String id;

  /**
   * Creates a handle.
   *
   * @param type the scheme of the identifier. Must not be null or blank.
   * @param id the identifier of the document in the scheme of the type. Must not be null or blank.
   */
  public AgentInstanceDocumentHandle(final String type, final String id) {
    if (type == null || type.trim().isEmpty()) {
      throw new IllegalArgumentException("type must not be null or blank");
    }
    if (id == null || id.trim().isEmpty()) {
      throw new IllegalArgumentException("id must not be null or blank");
    }
    this.type = type;
    this.id = id;
  }

  public String getType() {
    return type;
  }

  public String getId() {
    return id;
  }

  @Override
  public boolean equals(final Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof AgentInstanceDocumentHandle)) {
      return false;
    }
    final AgentInstanceDocumentHandle that = (AgentInstanceDocumentHandle) other;
    return type.equals(that.type) && id.equals(that.id);
  }

  @Override
  public int hashCode() {
    return Objects.hash(type, id);
  }

  @Override
  public String toString() {
    return "AgentInstanceDocumentHandle{type='" + type + "', id='" + id + "'}";
  }
}
