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
   * Returns the total bytes of committed entries between the reader's current position and the
   * current commit index, excluding any uncommitted tail entries.
   */
  default long committedBytesUntilEnd() {
    return bytesUntilEnd();
  }

  /**
   * Returns the total bytes of committed entries between the reader's current position and {@code
   * inclusiveEndIndex}, excluding entries after it or after the current commit index, without
   * reading them. Readers that do not know the commit index return {@link
   * #committedBytesUntilEnd()}.
   */
  default long committedBytesUntilIndex(final long inclusiveEndIndex) {
    return committedBytesUntilEnd();
  }

  /**
   * Installs an optional pacer invoked before each entry is read, with the entry's payload length
   * split into chunks of at most {@code chunkSizeBytes}. The pacer may block: it never runs while
   * the reader holds a journal lock. Pass a {@code null} consumer or a non-positive {@code
   * chunkSizeBytes} to disable pacing.
   */
  default void setReadPacer(
      final int chunkSizeBytes, final @Nullable IntConsumer beforeChunkRead) {}

  @Override
  void close();
}
