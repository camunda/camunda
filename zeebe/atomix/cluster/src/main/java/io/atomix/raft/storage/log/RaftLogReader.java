/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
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
package io.atomix.raft.storage.log;

import java.util.function.IntConsumer;
import org.jspecify.annotations.Nullable;

public interface RaftLogReader extends java.util.Iterator<IndexedRaftLogEntry>, AutoCloseable {

  /**
   * Reset the reader to the first index of the log.
   *
   * @return return the first index
   */
  long reset();

  /**
   * Seeks to the given index.
   *
   * @param index the index to seeks to
   * @return the index of the next record to be read
   */
  long seek(long index);

  /**
   * Seeks to the last index
   *
   * @return the index of the next record to be read
   */
  long seekToLast();

  /**
   * Seek to a record with the highest ASQN less than or equal to the given asqn.
   *
   * @param asqn the asqn to seek to
   * @return the index of the record that will be returned by {@link #next()}
   */
  long seekToAsqn(final long asqn);

  /**
   * Returns the total bytes of entries between the reader's current position and the end of the
   * log.
   *
   * @return the bytes until the end of the log
   */
  long bytesUntilEnd();

  /**
   * Installs an optional pacer that limits how fast this reader reads. The bytes of the records
   * returned by {@link #next()} are accumulated and charged to the pacer in chunks of {@code
   * chunkSizeBytes} before a later {@link #next()} reads, so up to one chunk and one record may be
   * read before the reader waits. The pacer never runs while the reader holds a journal lock, and
   * seeking does not invoke it. Pass {@code null} or a non-positive {@code chunkSizeBytes} to
   * disable pacing.
   *
   * <p>The pacer may block, so a reader with a pacer must only be used from threads that are
   * allowed to block, never from actor threads. Since an {@link IntConsumer} cannot throw {@link
   * InterruptedException}, a pacer wrapping a blocking limiter should restore the interrupt flag
   * with {@code Thread.currentThread().interrupt()} and throw an unchecked exception, so that
   * {@link #next()} aborts instead of reading on.
   */
  default void setReadPacer(
      final int chunkSizeBytes, final @Nullable IntConsumer beforeChunkRead) {}

  @Override
  void close();
}
