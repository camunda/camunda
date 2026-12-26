/*
 * Copyright 2015-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft.protocol;

import static com.google.common.base.MoreObjects.toStringHelper;

/** Base request for all client requests. */
public abstract class AbstractRaftRequest implements RaftRequest {

  // Not part of equals and hashCode: it is set by the sender when it sends, and it is 0 for every
  // partition that does not replace incarnations.
  private long incarnation;
  private transient boolean received;

  /** A received request keeps its sender's incarnation when forwarded, even if it is zero. */
  public void markReceived() {
    received = true;
  }

  public boolean isReceived() {
    return received;
  }

  /**
   * Returns the incarnation of the sender: the life of the member with the sender's id that sent
   * this request. It is 0 for a request of a sender that does not set it.
   */
  public long incarnation() {
    return incarnation;
  }

  /**
   * Sets the incarnation of the sender. The protocol of the sender calls this before it sends the
   * request, and only for a request whose sender is that server, not for one that it forwards.
   */
  public void stampIncarnation(final long incarnation) {
    this.incarnation = incarnation;
  }

  /**
   * Abstract request builder.
   *
   * @param <T> The builder type.
   * @param <U> The request type.
   */
  protected abstract static class Builder<T extends Builder<T, U>, U extends AbstractRaftRequest>
      implements RaftRequest.Builder<T, U> {

    /** Validates the builder. */
    protected void validate() {}

    @Override
    public String toString() {
      return toStringHelper(this).toString();
    }
  }
}
