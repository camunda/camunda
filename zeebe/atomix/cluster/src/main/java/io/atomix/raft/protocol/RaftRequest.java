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

import io.atomix.cluster.MemberId;

/** Base interface for requests. */
public interface RaftRequest extends RaftMessage {

  MemberId from();

  /**
   * Returns true if a member of the system partition rejects this request when its sender is on the
   * fence list. These are the requests that can make a stale replica of the sender act as a member:
   * a poll, a vote, an append, an install, a configure, a join, a forced configure and a
   * configuration read. Add a new request here if it can do that too.
   */
  static boolean isRejectedFromFencedSender(final RaftRequest request) {
    return request instanceof PollRequest
        || request instanceof VoteRequest
        || request instanceof AppendRequest
        || request instanceof VersionedAppendRequest
        || request instanceof InstallRequest
        || request instanceof ConfigureRequest
        || request instanceof JoinRequest
        || request instanceof ForceConfigureRequest
        || request instanceof ReadConfigurationRequest;
  }

  /**
   * Request builder.
   *
   * @param <T> The builder type.
   */
  interface Builder<T extends Builder<T, U>, U extends RaftRequest>
      extends io.atomix.utils.Builder<U> {}
}
