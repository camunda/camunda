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
package io.camunda.client.impl;

import java.time.Duration;

/** The limits of the connect timeout of the REST client. */
public final class ConnectTimeouts {

  /**
   * The longest connect timeout that is accepted. It is far above any useful value and only keeps
   * the connect deadline, the current time plus the timeout, from overflowing. See {@link
   * #validate(Duration)}.
   */
  public static final Duration MAX = Duration.ofHours(1);

  private ConnectTimeouts() {}

  /**
   * Rejects a negative connect timeout and one above {@link #MAX}.
   *
   * <p>The upper limit exists because httpcore5 adds the timeout to the current time in
   * milliseconds to get the connect deadline. A huge value such as {@code Long.MAX_VALUE}
   * milliseconds overflows to a deadline in the past, and every request fails at once.
   *
   * <p>One hour is far above any useful value. The operating system gives up on an unanswered
   * connect after about two minutes by default on Linux (the {@code tcp_syn_retries} setting), and
   * other systems and configurations use other values. Unless the operating system is configured to
   * wait much longer, a longer limit never takes effect. The value is rejected instead of capped,
   * so that a wrong setting is visible. {@link Duration#ZERO} disables the limit.
   *
   * @throws IllegalArgumentException if the timeout is negative or above {@link #MAX}
   */
  public static void validate(final Duration connectTimeout) {
    if (connectTimeout.isNegative()) {
      throw new IllegalArgumentException("The connect timeout must not be negative.");
    }
    if (connectTimeout.compareTo(MAX) > 0) {
      throw new IllegalArgumentException(
          String.format(
              "The connect timeout must not exceed 1 hour, but was %s. "
                  + "Use Duration.ZERO to disable the limit.",
              connectTimeout));
    }
  }
}
