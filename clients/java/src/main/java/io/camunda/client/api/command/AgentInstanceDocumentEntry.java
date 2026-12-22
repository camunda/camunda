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

import io.camunda.client.api.response.DocumentReferenceResponse;

/** A Camunda document and the handle that stands for it in the conversation of an agent. */
public final class AgentInstanceDocumentEntry {
  private final AgentInstanceDocumentHandle handle;
  private final DocumentReferenceResponse documentReference;

  /**
   * Creates an entry.
   *
   * @param handle the handle that stands for the document in the conversation. Must not be null.
   * @param documentReference the reference to the document. Must not be null.
   */
  public AgentInstanceDocumentEntry(
      final AgentInstanceDocumentHandle handle, final DocumentReferenceResponse documentReference) {
    if (handle == null) {
      throw new IllegalArgumentException("handle must not be null");
    }
    if (documentReference == null) {
      throw new IllegalArgumentException("documentReference must not be null");
    }
    this.handle = handle;
    this.documentReference = documentReference;
  }

  public AgentInstanceDocumentHandle getHandle() {
    return handle;
  }

  public DocumentReferenceResponse getDocumentReference() {
    return documentReference;
  }
}
