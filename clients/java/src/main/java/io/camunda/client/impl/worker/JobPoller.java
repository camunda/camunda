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
package io.camunda.client.impl.worker;

import io.camunda.client.api.response.ActivatedJob;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

@FunctionalInterface
public interface JobPoller {

  void poll(
      int maxJobsToActivate,
      Consumer<ActivatedJob> jobConsumer,
      IntConsumer doneCallback,
      Consumer<Throwable> errorCallback,
      BooleanSupplier openSupplier);

  /**
   * Same as {@link #poll(int, Consumer, IntConsumer, Consumer, BooleanSupplier)}, and also reports
   * when the response arrives. A job executor may run a job on the calling thread, so the done
   * callback can come long after the response; the response callback comes before any job is handed
   * to the job consumer.
   *
   * <p>A poller that does not report the arrival of the response never calls {@code
   * responseCallback}, and the caller has to treat the done callback as the end of the poll.
   *
   * @param responseCallback runs once when the poll got its response, before the activated jobs are
   *     consumed. Not called when the poll fails.
   */
  default void poll(
      final int maxJobsToActivate,
      final Consumer<ActivatedJob> jobConsumer,
      final Runnable responseCallback,
      final IntConsumer doneCallback,
      final Consumer<Throwable> errorCallback,
      final BooleanSupplier openSupplier) {
    poll(maxJobsToActivate, jobConsumer, doneCallback, errorCallback, openSupplier);
  }
}
