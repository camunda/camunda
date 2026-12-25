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
 * limitations under the License
 */
package io.atomix.raft.protocol;

import io.atomix.raft.RaftError;

/** Configuration installation response. */
public class ConfigureResponse extends AbstractRaftResponse {

  // The term of the responder, to tell a leader of an earlier term that it is behind. 0 if the
  // responder does not send it.
  private final long term;

  public ConfigureResponse(final Status status, final RaftError error) {
    this(status, error, 0L);
  }

  public ConfigureResponse(final Status status, final RaftError error, final long term) {
    super(status, error);
    this.term = term;
  }

  /** Returns the term of the responding member, or 0 if the response does not carry it. */
  public long term() {
    return term;
  }

  /**
   * Returns a new configure response builder.
   *
   * @return A new configure response builder.
   */
  public static Builder builder() {
    return new Builder();
  }

  /** Heartbeat response builder. */
  public static class Builder extends AbstractRaftResponse.Builder<Builder, ConfigureResponse> {

    private long term;

    /**
     * Sets the term of the responding member.
     *
     * @param term the term of the responder
     * @return the builder
     */
    public Builder withTerm(final long term) {
      this.term = term;
      return this;
    }

    @Override
    public ConfigureResponse build() {
      return new ConfigureResponse(status, error, term);
    }
  }
}
