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
package io.camunda.zeebe.exporter.api.context;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import org.jspecify.annotations.Nullable;

/** Creates an exporter-owned executor, optionally associated with a physical tenant. */
@FunctionalInterface
public interface ScheduledExecutorFactory {
  ScheduledExecutorFactory UNGATED =
      (corePoolSize, threadFactory, handler) ->
          new ScheduledThreadPoolExecutor(
              corePoolSize,
              threadFactoryOrDefault(threadFactory),
              rejectionHandlerOrDefault(handler));

  ScheduledThreadPoolExecutor create(
      int corePoolSize,
      @Nullable ThreadFactory threadFactory,
      @Nullable RejectedExecutionHandler handler);

  static ThreadFactory threadFactoryOrDefault(final @Nullable ThreadFactory threadFactory) {
    return threadFactory == null ? Executors.defaultThreadFactory() : threadFactory;
  }

  static RejectedExecutionHandler rejectionHandlerOrDefault(
      final @Nullable RejectedExecutionHandler handler) {
    return handler == null ? new ScheduledThreadPoolExecutor.AbortPolicy() : handler;
  }
}
