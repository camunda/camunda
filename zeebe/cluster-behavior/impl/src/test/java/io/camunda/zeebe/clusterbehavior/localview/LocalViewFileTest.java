/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.localview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32C;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

// the captured logs would otherwise also hold errors logged by tests of other classes
@Isolated
final class LocalViewFileTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);

  @TempDir private Path directory;

  private final LogCapturer logs = LogCapturer.capturing(LocalViewFile.class, Level.TRACE);

  @AfterEach
  void stopCapturingLogs() {
    logs.close();
  }

  @Test
  void shouldReadTheViewAfterARestart() throws IOException {
    // given ordinals this binary does not know, including words past the first one
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 63, 64, 1000);
    new LocalViewFile(directory).write(view);

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 63, 64, 1000));
    assertThat(read.behaviorVersion()).isEqualTo(VERSION);
  }

  @Test
  void shouldReadAnEmptyViewWhenThereIsNoFile() {
    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertThat(read.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldReadTheLastViewWritten() throws IOException {
    // given
    final var file = new LocalViewFile(directory);
    final var newerVersion = new SemanticVersion(8, 13, 0, null, null);
    file.write(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9));

    // when
    file.write(ClusterBehavior.ofOrdinals(newerVersion, 1));

    // then
    final var read = file.read();
    assertThat(read).isEqualTo(ClusterBehavior.ofOrdinals(newerVersion, 1));
    assertThat(read.behaviorVersion()).isEqualTo(newerVersion);
  }

  @Test
  void shouldReadAViewWithAPropertyAddedByANewerBinary() throws IOException {
    // given the body of a view with one more property at the end: the key "x" with the value 7
    final var content = writeNonEmptyView();
    final var body =
        ByteBuffer.allocate(content.length - LocalViewFile.HEADER_LENGTH + 3)
            .put((byte) 0x84) // a map of 4 properties instead of 3
            .put(
                content,
                LocalViewFile.HEADER_LENGTH + 1,
                content.length - LocalViewFile.HEADER_LENGTH - 1)
            .put(new byte[] {(byte) 0xa1, 'x', 7})
            .array();
    replaceFile(withHeader(body));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 63, 64, 1000));
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldReadAnEmptyViewWhenTheFileCannotBeRead() throws IOException {
    // given a directory where the file should be
    Files.createDirectory(directory.resolve(LocalViewFile.FILE_NAME));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the file cannot be read");
  }

  @Test
  void shouldReadAnEmptyViewWhenTheFileIsShorterThanTheHeader() throws IOException {
    // given
    replaceFile(Arrays.copyOf(writeNonEmptyView(), LocalViewFile.HEADER_LENGTH - 1));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the file has only 8 bytes, fewer than the 9 bytes of its header");
  }

  @Test
  void shouldReadAnEmptyViewWhenTheFileHasOnlyAHeader() throws IOException {
    // given
    replaceFile(withHeader(new byte[0]));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the content of the file is not a valid view");
  }

  @Test
  void shouldReadAnEmptyViewWhenTheFileIsLargerThanTheLimit() throws IOException {
    // given
    replaceFile(new byte[LocalViewFile.MAX_FILE_LENGTH + 1]);

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the file is larger than the limit of 1048576 bytes");
  }

  @Test
  void shouldReadAViewThatFillsTheLargestFile() throws IOException {
    // given
    final var view = viewWithFileLength(LocalViewFile.MAX_FILE_LENGTH);
    final var file = new LocalViewFile(directory);

    // when
    file.write(view);

    // then
    assertThat(directory.resolve(LocalViewFile.FILE_NAME)).hasSize(LocalViewFile.MAX_FILE_LENGTH);
    assertThat(file.read()).isEqualTo(view);
  }

  @Test
  void shouldNotWriteAViewTooLargeToReadBack() throws IOException {
    // given
    final var file = new LocalViewFile(directory);
    file.write(ClusterBehavior.ofOrdinals(VERSION, 7));
    final var tooLarge = viewWithFileLength(LocalViewFile.MAX_FILE_LENGTH + 1);

    // when
    final var thrown = catchThrowable(() -> file.write(tooLarge));

    // then
    assertThat(thrown)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected a file of at most 1048576 bytes, but the view needs a file of 1048577 bytes");
    assertThat(file.read()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 7));
  }

  @Test
  void shouldReadAnEmptyViewWhenTheFormatVersionIsNewer() throws IOException {
    // given
    final var content = writeNonEmptyView();
    content[0] = LocalViewFile.VERSION + 1;
    replaceFile(content);

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the file has format version 2, and only format version 1 can be read");
  }

  @Test
  void shouldReadAnEmptyViewWhenTheChecksumDoesNotMatch() throws IOException {
    // given a bit flipped in the last byte of the body
    final var content = writeNonEmptyView();
    content[content.length - 1] ^= 1;
    replaceFile(content);

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the checksum in the header does not match the content of the file");
  }

  @Test
  void shouldReadAnEmptyViewWhenBytesFollowTheView() throws IOException {
    // given a valid header, and a 0 after the view, which is a whole msgpack value on its own
    final var content = writeNonEmptyView();
    final var body = Arrays.copyOfRange(content, LocalViewFile.HEADER_LENGTH, content.length + 1);
    replaceFile(withHeader(body));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError(
        "the view in the file is %d bytes long, but the file has %d bytes after its header"
            .formatted(body.length - 1, body.length));
  }

  @Test
  void shouldReadAnEmptyViewWhenTheContentIsNotAView() throws IOException {
    // given a valid header, and the msgpack string "a" as the body
    replaceFile(withHeader(new byte[] {(byte) 0xa1, 'a'}));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertLoggedError("the content of the file is not a valid view");
  }

  @Test
  void shouldReplaceAnUnreadableFileOnTheNextWrite() throws IOException {
    // given
    replaceFile(new byte[] {1, 2, 3});
    final var file = new LocalViewFile(directory);

    // when
    file.write(ClusterBehavior.ofOrdinals(VERSION, 5));

    // then
    assertThat(file.read()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 5));
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldIgnoreATempFileLeftByACrash() throws IOException {
    // given a crash during a write, after the new view was partly written to the temp file
    final var file = new LocalViewFile(directory);
    file.write(ClusterBehavior.ofOrdinals(VERSION, 7));
    Files.write(tempFile(), new byte[] {1, 2, 3});

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 7));
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldWriteOverATempFileLeftByACrash() throws IOException {
    // given a temp file left by a crash, longer than the next view
    Files.write(tempFile(), new byte[1024]);
    final var file = new LocalViewFile(directory);

    // when
    file.write(ClusterBehavior.ofOrdinals(VERSION, 7));

    // then
    assertThat(file.read()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 7));
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldKeepThePreviousViewWhenAWriteFails() throws IOException {
    // given
    final var file = new LocalViewFile(directory);
    file.write(ClusterBehavior.ofOrdinals(VERSION, 7));
    // the temp file cannot be written if a directory is in its place
    Files.createDirectory(tempFile());

    // when
    final var thrown = catchThrowable(() -> file.write(ClusterBehavior.ofOrdinals(VERSION, 7, 8)));

    // then
    assertThat(thrown).isInstanceOf(IOException.class);
    assertThat(new LocalViewFile(directory).read())
        .isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 7));
  }

  /**
   * Writes a view that is not empty, so that a test can tell the view in the file apart from the
   * empty view it reads when the file is damaged.
   *
   * @return the content of the file
   */
  private byte[] writeNonEmptyView() throws IOException {
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0, 63, 64, 1000));
    return Files.readAllBytes(directory.resolve(LocalViewFile.FILE_NAME));
  }

  private void replaceFile(final byte[] content) throws IOException {
    Files.write(directory.resolve(LocalViewFile.FILE_NAME), content);
  }

  private Path tempFile() {
    return directory.resolve(LocalViewFile.FILE_NAME + ".tmp");
  }

  private void assertLoggedError(final String reason) {
    assertThat(logs.messagesAt(Level.ERROR))
        .singleElement(STRING)
        .contains(directory.resolve(LocalViewFile.FILE_NAME).toString())
        .contains(reason);
  }

  /** Puts a header with the current format version and a matching checksum before the body. */
  private static byte[] withHeader(final byte[] body) {
    final var checksum = new CRC32C();
    checksum.update(body);
    return ByteBuffer.allocate(LocalViewFile.HEADER_LENGTH + body.length)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put(LocalViewFile.VERSION)
        .putLong(checksum.getValue())
        .put(body)
        .array();
  }

  /**
   * A view whose file has the given length. Each word of its bitmask takes one byte in the file, so
   * the number of words sets the length.
   */
  private static ClusterBehavior viewWithFileLength(final int fileLength) {
    final int sampleWords = 100_000;
    final int bytesBesidesTheWords = fileLength(viewWithWords(sampleWords)) - sampleWords;
    return viewWithWords(fileLength - bytesBesidesTheWords);
  }

  /** A view whose bitmask is all 0 words, then a last word of 1: each one is a 1-byte integer. */
  private static ClusterBehavior viewWithWords(final int words) {
    return ClusterBehavior.ofOrdinals(VERSION, (words - 1) * Long.SIZE);
  }

  private static int fileLength(final ClusterBehavior view) {
    return LocalViewFile.HEADER_LENGTH + ClusterBehaviorValue.fromClusterBehavior(view).getLength();
  }
}
