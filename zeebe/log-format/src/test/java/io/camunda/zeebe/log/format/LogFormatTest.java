/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MemberType;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.journal.file.MessageHeaderEncoder;
import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import javax.xml.parsers.DocumentBuilderFactory;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

final class LogFormatTest {

  // message header (8 bytes) + RaftLogEntry block (term: 8 bytes, type: 1 byte)
  private static final int RAFT_LOG_ENTRY_LENGTH = 17;
  private static final int RAFT_LOG_ENTRY_VERSION_OFFSET = 6;
  private static final short NEWER_SCHEMA_VERSION =
      (short) (RaftLogEntryEncoder.SCHEMA_VERSION + 1);
  private static final int RAFT_LOG_ENTRY_TYPE_OFFSET = RAFT_LOG_ENTRY_LENGTH - 1;

  @Property(tries = 150)
  void shouldRoundTripJournalRecordRaftEntryAndRawRecords(
      @ForAll("records") final List<TestRecord> expectedRecords) {
    // given
    final var appData = encodeRecords(expectedRecords, 100L);
    final var raftBytes =
        encodeApplicationEntry(7L, 100L, 100L + expectedRecords.size() - 1, appData);
    final var journalBytes = encodeJournalRecord(42L, 100L, raftBytes);

    // also wrap inside a non-zero offset slice to verify relative indexing
    final var padded = new byte[19 + journalBytes.capacity() + 11];
    journalBytes.getBytes(0, padded, 19, journalBytes.capacity());
    final var sliced = new UnsafeBuffer(padded, 19, journalBytes.capacity());

    // when
    final var journalRecord = JournalRecord.readFrom(sliced);
    final var raftEntry = journalRecord.readRaftEntry();
    final var scanned = new ArrayList<CapturedRecord>();
    final var seenInstances = new ArrayList<RawLogRecord>();
    try (var cursor = raftEntry.records()) {
      for (RawLogRecord record; (record = cursor.next()) != null; ) {
        seenInstances.add(record);
        scanned.add(CapturedRecord.of(record));
      }
    }

    // then
    assertThat(journalRecord.index()).isEqualTo(42L);
    assertThat(journalRecord.asqn()).isEqualTo(100L);
    assertThat(raftEntry).isInstanceOf(RaftEntry.Application.class);
    final var app = (RaftEntry.Application) raftEntry;
    assertThat(app.term()).isEqualTo(7L);
    assertThat(app.lowestPosition()).isEqualTo(100L);
    assertThat(app.highestPosition()).isEqualTo(100L + expectedRecords.size() - 1);

    // single reused flyweight instance across the traversal
    assertThat(seenInstances).hasSize(expectedRecords.size());
    final var firstInstance = seenInstances.getFirst();
    assertThat(seenInstances).allSatisfy(instance -> assertThat(instance).isSameAs(firstInstance));

    assertThat(scanned).hasSize(expectedRecords.size());
    for (int i = 0; i < expectedRecords.size(); i++) {
      final var expected = expectedRecords.get(i);
      final var actual = scanned.get(i);
      assertThat(actual.version()).isEqualTo((short) 1);
      assertThat(actual.shouldSkipProcessing()).isEqualTo(expected.skipProcessing());
      assertThat(actual.position()).isEqualTo(100L + i);
      assertThat(actual.sourceRecordPosition()).isEqualTo(expected.sourceRecordPosition());
      assertThat(actual.key()).isEqualTo(expected.key());
      assertThat(actual.timestamp()).isEqualTo(expected.timestamp());
      assertThat(actual.metadata()).isEqualTo(expected.metadata());
      assertThat(actual.value()).isEqualTo(expected.value());
    }
  }

  @Test
  void shouldReadConfigurationEntryAndYieldNoRecords() {
    // given
    final var raftBytes = encodeConfigurationEntry(9L, 123456L, List.of("0", "1"), List.of("0"));
    final var journalBytes = encodeJournalRecord(12L, -1L, raftBytes);

    // when
    final var raftEntry = JournalRecord.readFrom(journalBytes).readRaftEntry();

    // then
    assertThat(raftEntry)
        .isEqualTo(
            new RaftEntry.Configuration(
                9L,
                123456L,
                List.of(
                    new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 123456L, "0"),
                    new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 123456L, "1")),
                List.of(new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 123456L, "0"))));
    assertThat(readPositions(raftEntry.records())).isEmpty();
  }

  @Test
  void shouldReadInitialEntryAndYieldNoRecords() {
    // given
    final var raftBytes = encodeInitialEntry(5L);
    final var journalBytes = encodeJournalRecord(1L, -1L, raftBytes);

    // when
    final var raftEntry = JournalRecord.readFrom(journalBytes).readRaftEntry();

    // then
    assertThat(raftEntry).isEqualTo(new RaftEntry.Initial(5L));
    assertThat(readPositions(raftEntry.records())).isEmpty();
  }

  @Test
  void shouldYieldNoRecordsForEmptyApplicationData() {
    final var emptyApp = new UnsafeBuffer(new byte[0]);
    final var raftBytes = encodeApplicationEntry(2L, 0L, 0L, emptyApp);
    assertThat(readPositions(RaftEntry.readFrom(raftBytes).records())).isEmpty();
  }

  @Test
  void shouldReuseJournalRecordReaderAcrossRecords() {
    // given
    final var first = encodeJournalRecord(1L, 10L, encodeInitialEntry(1L));
    final var second =
        encodeJournalRecord(2L, -1L, encodeConfigurationEntry(2L, 5L, List.of("0"), List.of()));
    final var reader = new JournalRecordReader();

    // when
    final var firstData = reader.wrap(first).data();
    final var firstFields = List.of(reader.index(), reader.asqn(), (long) reader.dataOffset());
    final var firstEntry = RaftEntry.readFrom(firstData);
    final var secondData = reader.wrap(second).data();

    // then
    final var expectedSecond = JournalRecord.readFrom(second);
    assertThat(firstFields)
        .containsExactly(1L, 10L, (long) (first.capacity() - RAFT_LOG_ENTRY_LENGTH));
    assertThat(firstEntry).isEqualTo(new RaftEntry.Initial(1L));
    assertThat(secondData).isSameAs(firstData).isEqualTo(expectedSecond.data());
    assertThat(reader.index()).isEqualTo(expectedSecond.index());
    assertThat(reader.asqn()).isEqualTo(expectedSecond.asqn());
    assertThat(reader.dataOffset()).isEqualTo(second.capacity() - secondData.capacity());
  }

  @Test
  void shouldKeepEntriesReadByReusedRaftEntryReaderIndependent() {
    // given
    final var firstApp =
        encodeRecords(List.of(new TestRecord(1, -1, 3, false, new byte[4], new byte[2])), 10L);
    final var secondApp =
        encodeRecords(List.of(new TestRecord(2, -1, 4, false, new byte[6], new byte[1])), 20L);
    final var reader = new RaftEntryReader();

    // when
    final var first = reader.read(encodeApplicationEntry(1L, 10L, 10L, firstApp));
    final var second = reader.read(encodeApplicationEntry(2L, 20L, 20L, secondApp));

    // then
    assertThat(first).isInstanceOf(RaftEntry.Application.class);
    assertThat(((RaftEntry.Application) first).applicationData()).isEqualTo(firstApp);
    assertThat(((RaftEntry.Application) second).applicationData()).isEqualTo(secondApp);
    assertThat(readPositions(first.records())).containsExactly(10L);
    assertThat(readPositions(second.records())).containsExactly(20L);
  }

  @Test
  void shouldDetachJournalRecordReaderFromWrappedBufferOnReset() {
    // given - a small record sliced out of a large backing array
    final var large = new byte[1 << 20];
    final var journalBytes = encodeJournalRecord(3L, 10L, encodeInitialEntry(1L));
    final var slice = sliceOf(large, journalBytes);
    final var reader = new JournalRecordReader();
    reader.wrap(slice);
    assertThat(isReachable(reader, large)).isTrue();

    // when
    reader.reset();

    // then
    assertThat(isReachable(reader, large)).isFalse();
    assertThat(reader.data().capacity()).isZero();
    assertThat(reader.wrap(journalBytes).index()).isEqualTo(3L);
  }

  @Test
  void shouldDetachRaftEntryReaderFromApplicationEntryBufferOnReset() {
    // given
    final var large = new byte[1 << 20];
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 3, false, new byte[4], new byte[2])), 10L);
    final var raftBytes = encodeApplicationEntry(1L, 10L, 10L, appData);
    final var reader = new RaftEntryReader();
    final var records = reader.readRecords(sliceOf(large, raftBytes));
    assertThat(isReachable(reader, large)).isTrue();

    // when
    reader.reset();

    // then
    assertThat(isReachable(reader, large)).isFalse();
    assertThat(records.next()).isNull();
    assertThat(readPositions(reader.readRecords(raftBytes))).containsExactly(10L);
  }

  @Test
  void shouldDetachRaftEntryReaderFromConfigurationEntryBufferOnReset() {
    // given
    final var large = new byte[1 << 20];
    final var raftBytes = encodeConfigurationEntry(9L, 5L, List.of("0", "1"), List.of("0"));
    final var reader = new RaftEntryReader();
    reader.read(sliceOf(large, raftBytes));
    assertThat(isReachable(reader, large)).isTrue();

    // when
    reader.reset();

    // then
    assertThat(isReachable(reader, large)).isFalse();
    assertThat(reader.read(raftBytes)).isInstanceOf(RaftEntry.Configuration.class);
  }

  private static UnsafeBuffer sliceOf(final byte[] backing, final DirectBuffer content) {
    content.getBytes(0, backing, 5, content.capacity());
    return new UnsafeBuffer(backing, 5, content.capacity());
  }

  /** Whether {@code target} is reachable through fields of {@code root}'s library objects. */
  private static boolean isReachable(final Object root, final Object target) {
    final var visited = Collections.newSetFromMap(new IdentityHashMap<>());
    final var pending = new ArrayDeque<>(List.of(root));
    while (!pending.isEmpty()) {
      final var object = pending.pop();
      if (!visited.add(object)) {
        continue;
      }
      for (var type = object.getClass(); type != null; type = type.getSuperclass()) {
        for (final var field : type.getDeclaredFields()) {
          if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
            continue;
          }
          final Object value;
          try {
            field.setAccessible(true);
            value = field.get(object);
          } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
          }
          if (value == target) {
            return true;
          }
          if (value != null && isLibraryObject(value)) {
            pending.push(value);
          }
        }
      }
    }
    return false;
  }

  private static boolean isLibraryObject(final Object value) {
    final var name = value.getClass().getName();
    return name.startsWith("io.camunda.")
        || name.startsWith("io.atomix.")
        || name.startsWith("org.agrona.");
  }

  @Test
  void shouldReadRecordsWithOneReusedCursorPerRaftEntryReader() {
    // given
    final var firstEntry =
        encodeApplicationEntry(
            1L,
            10L,
            11L,
            encodeRecords(
                List.of(
                    new TestRecord(1, -1, 3, false, new byte[4], new byte[2]),
                    new TestRecord(2, -1, 3, false, new byte[4], new byte[2])),
                10L));
    final var secondEntry =
        encodeApplicationEntry(
            1L,
            20L,
            20L,
            encodeRecords(List.of(new TestRecord(3, -1, 4, true, new byte[1], new byte[9])), 20L));
    final var reader = new RaftEntryReader();

    // when
    final var firstCursor = reader.readRecords(firstEntry);
    final var firstPositions = readPositions(firstCursor);
    final var secondCursor = reader.readRecords(secondEntry);

    // then
    assertThat(firstPositions).containsExactly(10L, 11L);
    assertThat(secondCursor).isSameAs(firstCursor);
    assertThat(readPositions(secondCursor)).containsExactly(20L);
    assertThat(readPositions(reader.readRecords(encodeInitialEntry(2L)))).isEmpty();
    assertThat(
            readPositions(
                reader.readRecords(
                    encodeConfigurationEntry(2L, 5L, List.of("0", "1"), List.of("0")))))
        .isEmpty();
  }

  @Test
  void shouldKeepReadRecordsCursorIndependentOfInterleavedReadCalls() {
    // given: A has two larger records, B is shorter so aliasing reader.applicationData would
    // either yield B's records or read past B's capacity
    final var recordA1 = new TestRecord(1, -1, 3, false, new byte[] {1, 2, 3, 4}, new byte[] {9});
    final var recordA2 =
        new TestRecord(2, 10, 4, true, new byte[] {5, 6, 7, 8}, new byte[] {10, 11, 12});
    final var entryA =
        encodeApplicationEntry(1L, 10L, 11L, encodeRecords(List.of(recordA1, recordA2), 10L));
    final var entryB =
        encodeApplicationEntry(
            2L,
            20L,
            20L,
            encodeRecords(List.of(new TestRecord(3, -1, 5, false, new byte[1], new byte[1])), 20L));
    final var reader = new RaftEntryReader();

    // when: interleave read(B) both before consuming and mid-iteration of readRecords(A)
    final var cursorBefore = reader.readRecords(entryA);
    final var readBefore = reader.read(entryB);
    assertThat(readPositions(cursorBefore)).containsExactly(10L, 11L);
    assertThat(readPositions(readBefore.records())).containsExactly(20L);

    try (var cursorMid = reader.readRecords(entryA)) {
      final var first = cursorMid.next();
      assertThat(first).isNotNull();
      final var readMid = reader.read(entryB);
      // even the already-returned flyweight stays valid until the next readRecords() / next()
      assertThat(CapturedRecord.of(first))
          .usingRecursiveComparison()
          .isEqualTo(
              new CapturedRecord(
                  (short) 1, false, 10L, -1L, 1L, 3L, recordA1.metadata(), recordA1.value()));
      final var second = cursorMid.next();
      assertThat(second).isNotNull();
      assertThat(CapturedRecord.of(second))
          .usingRecursiveComparison()
          .isEqualTo(
              new CapturedRecord(
                  (short) 1, true, 11L, 10L, 2L, 4L, recordA2.metadata(), recordA2.value()));
      assertThat(cursorMid.next()).isNull();
      assertThat(readPositions(readMid.records())).containsExactly(20L);
    }
  }

  @Test
  void shouldReadIncarnationsFencedMembersAndMembershipVersionOfConfigurationEntry() {
    // given
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(9L).type(EntryType.ConfigurationEntry);
    final int cfgOffset = header.encodedLength() + raftEncoder.encodedLength();
    final var cfgEncoder = new ConfigurationEntryEncoder();
    cfgEncoder.wrapAndApplyHeader(buffer, cfgOffset, header).timestamp(77L).membershipVersion(42L);
    cfgEncoder
        .newMembersCount(2)
        .next()
        .type(MemberType.ACTIVE)
        .updated(5L)
        .incarnation(3L)
        .putMemberId(new byte[] {'0'}, 0, 1)
        .next()
        .type(MemberType.PASSIVE)
        .updated(6L)
        .incarnation(Long.MAX_VALUE)
        .putMemberId(new byte[] {'1'}, 0, 1);
    cfgEncoder.oldMembersCount(0);
    cfgEncoder
        .fencedCount(2)
        .next()
        .incarnation(1L)
        .putMemberId(new byte[] {'2'}, 0, 1)
        .next()
        .incarnation(2L)
        .putMemberId(new byte[] {'3'}, 0, 1);
    final var bytes =
        new UnsafeBuffer(
            buffer, 0, cfgOffset + header.encodedLength() + cfgEncoder.encodedLength());

    // when, then
    assertThat(RaftEntry.readFrom(bytes))
        .isEqualTo(
            new RaftEntry.Configuration(
                9L,
                77L,
                List.of(
                    new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 5L, "0", 3L),
                    new RaftEntry.Member(RaftEntry.MemberType.PASSIVE, 6L, "1", Long.MAX_VALUE)),
                List.of(),
                List.of(new RaftEntry.Fenced("2", 1L), new RaftEntry.Fenced("3", 2L)),
                42L));
  }

  @Test
  void shouldRejectVersion5ConfigurationEntryWithBlocksShorterThanVersion5() {
    // given: blocks of version 4 hold neither the membership version nor an incarnation, and a
    // decoder of version 5 would read the bytes after them
    final var shortEntryBlock = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(shortEntryBlock, off, 9, 1, 8, 5);
    shortEntryBlock.putLong(off, 3L, LITTLE_ENDIAN);
    shortEntryBlock.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    off += writeHeader(shortEntryBlock, off, 8, 4, 8, 5);
    off += 8;
    off = writeRawMemberGroup(shortEntryBlock, off, 17, 0);
    off = writeRawMemberGroup(shortEntryBlock, off, 17, 0);
    off = writeEmptyFencedGroup(shortEntryBlock, off, 5);
    final var entryBlock = new UnsafeBuffer(shortEntryBlock, 0, off);

    // when, then
    assertThatThrownBy(() -> RaftEntry.readFrom(entryBlock))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("configuration entry (version 5) block of at least 16 bytes");
    assertThatThrownBy(() -> RaftEntry.readFrom(encodeRawConfigEntry(5, 9, 1, 17, 0)))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("newMembers entries of at least 17 bytes");
  }

  @Test
  void shouldPinConfigurationEntryMemberGroupsToSingleMemberIdVarData() throws Exception {
    // groupSizeEncoding carries only (blockLength, numInGroup), so existing repeating groups
    // cannot safely add nested groups or extra <data> fields without breaking older SBE decoders
    final var factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    final Document document;
    try (var schema =
        Objects.requireNonNull(
            LogFormatTest.class.getResourceAsStream("/raft-entry-schema.xml"),
            "raft-entry-schema.xml resource")) {
      document = factory.newDocumentBuilder().parse(schema);
    }

    final var messages = document.getElementsByTagNameNS("*", "message");
    Element configMessage = null;
    for (int i = 0; i < messages.getLength(); i++) {
      final var element = (Element) messages.item(i);
      if ("ConfigurationEntry".equals(element.getAttribute("name"))) {
        configMessage = element;
        break;
      }
    }
    assertThat(configMessage).as("ConfigurationEntry message in raft-entry-schema.xml").isNotNull();

    final var checkedGroups = new ArrayList<String>();
    final var children = Objects.requireNonNull(configMessage).getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (!(children.item(i) instanceof final Element child)
          || !"group".equals(child.getLocalName())) {
        continue;
      }
      final var groupName = child.getAttribute("name");
      if (!"newMembers".equals(groupName) && !"oldMembers".equals(groupName)) {
        continue;
      }
      checkedGroups.add(groupName);
      final var dataFields = new ArrayList<String>();
      final var nestedGroups = new ArrayList<String>();
      final var groupChildren = child.getChildNodes();
      for (int j = 0; j < groupChildren.getLength(); j++) {
        if (!(groupChildren.item(j) instanceof final Element groupChild)) {
          continue;
        }
        if ("data".equals(groupChild.getLocalName())) {
          dataFields.add(groupChild.getAttribute("name"));
        } else if ("group".equals(groupChild.getLocalName())) {
          nestedGroups.add(groupChild.getAttribute("name"));
        }
      }
      assertThat(nestedGroups).as("nested groups in ConfigurationEntry.%s", groupName).isEmpty();
      assertThat(dataFields)
          .as("varData fields in ConfigurationEntry.%s", groupName)
          .containsExactly("memberId");
    }
    assertThat(checkedGroups).containsExactly("newMembers", "oldMembers");
  }

  @Test
  void shouldValidateEntriesReadAsRecordsAndRecoverAfterFailure() {
    // given
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 3, false, new byte[4], new byte[2])), 7L);
    final var entry = encodeApplicationEntry(1L, 7L, 7L, appData);
    final var reader = new RaftEntryReader();

    // when - then
    assertThatThrownBy(() -> reader.readRecords(withTrailingByte(entry)))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("application entry");
    assertThatThrownBy(() -> reader.readRecords(new UnsafeBuffer(entry, 0, 20)))
        .isInstanceOf(MalformedLogEntryException.class);
    assertThatThrownBy(() -> reader.readRecords(withTrailingByte(encodeRawConfigEntryV1())))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("configuration entry");
    assertThat(readPositions(reader.readRecords(entry))).containsExactly(7L);
  }

  @Test
  void shouldValidateOldMembersGroupAtExactVersion2Boundary() {
    // given: ConfigurationEntry at version 2 (the exact sinceVersion of oldMembers) missing
    // oldMembers
    final var buf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(buf, off, 9, 1, 8, 2);
    buf.putLong(off, 3L, LITTLE_ENDIAN);
    buf.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    off += writeHeader(buf, off, 8, 4, 8, 2);
    buf.putLong(off, 7777L, LITTLE_ENDIAN);
    off += 8;
    // empty newMembers group (blockLength=9, numInGroup=0), then EOF before oldMembers header
    buf.putShort(off, (short) 9, LITTLE_ENDIAN);
    buf.putByte(off + 2, (byte) 0);
    off += 3;

    final var truncated = new UnsafeBuffer(buf, 0, off);
    assertThatThrownBy(() -> RaftEntry.readFrom(truncated))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("oldMembers");
  }

  @Test
  void shouldRejectConfigurationEntryWithMemberBlockExceedingBuffer() {
    final var buf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(buf, off, 9, 1, 8, 1);
    buf.putLong(off, 3L, LITTLE_ENDIAN);
    buf.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    off += writeHeader(buf, off, 8, 4, 8, 1);
    buf.putLong(off, 7777L, LITTLE_ENDIAN);
    off += 8;
    // newMembers group claiming blockLength=500 with 1 entry, only 4 bytes follow
    buf.putShort(off, (short) 500, LITTLE_ENDIAN);
    buf.putByte(off + 2, (byte) 1);
    off += 3;
    buf.putInt(off, 0, LITTLE_ENDIAN);
    off += 4;

    final var malformed = new UnsafeBuffer(buf, 0, off);
    assertThatThrownBy(() -> RaftEntry.readFrom(malformed))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("newMembers entry");
  }

  @Test
  void shouldSupportExtendedAndEmptyMemberBlocks() {
    // Empty member groups with blockLength=0 are accepted
    assertThat(RaftEntry.readFrom(encodeRawConfigEntry(2, 0, 0, 0, 0)))
        .isEqualTo(new RaftEntry.Configuration(3L, 7777L, List.of(), List.of()));

    // Forward-compatible extended member blocks (blockLength=16 > 9) are accepted
    assertThat(RaftEntry.readFrom(encodeRawConfigEntry(4, 16, 1, 16, 1)))
        .isEqualTo(
            new RaftEntry.Configuration(
                3L,
                7777L,
                List.of(new RaftEntry.Member(RaftEntry.MemberType.INACTIVE, 0L, "0")),
                List.of(new RaftEntry.Member(RaftEntry.MemberType.INACTIVE, 0L, "0"))));
  }

  @Test
  void shouldRejectNullMemberTypeAndMapFutureMemberTypesToUnknown() {
    // NULL_VAL (255) is rejected for required MemberType
    final var nullNew = encodeRawConfigEntryWithTypes(4, MemberType.NULL_VAL.value(), 0);
    assertThatThrownBy(() -> RaftEntry.readFrom(nullNew))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("member type");

    final var nullOld =
        encodeRawConfigEntryWithTypes(5, MemberType.ACTIVE.value(), MemberType.NULL_VAL.value());
    assertThatThrownBy(() -> RaftEntry.readFrom(nullOld))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("member type");

    // Forward-compatible future member types decode as UNKNOWN, while truncated memberId fails
    final var futureTypes = encodeRawConfigEntryWithTypes(NEWER_SCHEMA_VERSION, 99, 98);
    assertThat(RaftEntry.readFrom(futureTypes))
        .isEqualTo(
            new RaftEntry.Configuration(
                3L,
                7777L,
                List.of(new RaftEntry.Member(RaftEntry.MemberType.UNKNOWN, 0L, "0")),
                List.of(new RaftEntry.Member(RaftEntry.MemberType.UNKNOWN, 0L, "0"))));
    // the fenced group (4 bytes) follows the old members, so cut it and one byte of the memberId
    assertThatThrownBy(
            () -> RaftEntry.readFrom(new UnsafeBuffer(futureTypes, 0, futureTypes.capacity() - 5)))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("memberId");

    // Oversized memberId length (Integer.MAX_VALUE) fails cleanly before allocating byte[]
    final var oversizedMemberId = new byte[futureTypes.capacity()];
    futureTypes.getBytes(0, oversizedMemberId);
    final var oversizedBuf = new UnsafeBuffer(oversizedMemberId);
    // newMembers memberId length sits right after RaftLogEntry(17) + ConfigEntry(24) + header(3) +
    // block(17) = byte 61
    oversizedBuf.putInt(61, Integer.MAX_VALUE, LITTLE_ENDIAN);
    assertThatThrownBy(() -> RaftEntry.readFrom(oversizedBuf))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("memberId");
  }

  private static DirectBuffer encodeRawConfigEntryWithTypes(
      final int version, final int newType, final int oldType) {
    final var buf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(buf, off, 9, 1, 8, version);
    buf.putLong(off, 3L, LITTLE_ENDIAN);
    buf.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    final int entryBlock = version >= 5 ? 16 : 8;
    off += writeHeader(buf, off, entryBlock, 4, 8, version);
    buf.putLong(off, 7777L, LITTLE_ENDIAN);
    off += entryBlock;
    off = writeSingleRawMemberGroup(buf, off, newType, version);
    off = writeSingleRawMemberGroup(buf, off, oldType, version);
    off = writeEmptyFencedGroup(buf, off, version);
    return new UnsafeBuffer(buf, 0, off);
  }

  /** Version 5 added the fenced group, after the old members. */
  private static int writeEmptyFencedGroup(
      final MutableDirectBuffer buf, final int off, final int version) {
    if (version < 5) {
      return off;
    }
    buf.putShort(off, (short) 8, LITTLE_ENDIAN);
    buf.putShort(off + 2, (short) 0, LITTLE_ENDIAN);
    return off + 4;
  }

  private static int writeSingleRawMemberGroup(
      final MutableDirectBuffer buf, int off, final int memberType, final int version) {
    final int memberBlock = version >= 5 ? 17 : 9;
    buf.putShort(off, (short) memberBlock, LITTLE_ENDIAN);
    buf.putByte(off + 2, (byte) 1);
    off += 3;
    buf.putByte(off, (byte) memberType);
    off += memberBlock;
    buf.putInt(off, 1, LITTLE_ENDIAN);
    off += 4;
    buf.putByte(off, (byte) '0');
    off += 1;
    return off;
  }

  private static DirectBuffer encodeRawConfigEntry(
      final int version,
      final int newBlockLength,
      final int newCount,
      final int oldBlockLength,
      final int oldCount) {
    final var buf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(buf, off, 9, 1, 8, version);
    buf.putLong(off, 3L, LITTLE_ENDIAN);
    buf.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    final int entryBlock = version >= 5 ? 16 : 8;
    off += writeHeader(buf, off, entryBlock, 4, 8, version);
    buf.putLong(off, 7777L, LITTLE_ENDIAN);
    off += entryBlock;
    off = writeRawMemberGroup(buf, off, newBlockLength, newCount);
    off = writeRawMemberGroup(buf, off, oldBlockLength, oldCount);
    off = writeEmptyFencedGroup(buf, off, version);
    return new UnsafeBuffer(buf, 0, off);
  }

  private static int writeRawMemberGroup(
      final MutableDirectBuffer buf, int off, final int blockLength, final int count) {
    buf.putShort(off, (short) blockLength, LITTLE_ENDIAN);
    buf.putByte(off + 2, (byte) count);
    off += 3;
    for (int i = 0; i < count; i++) {
      off += blockLength;
      buf.putInt(off, 1, LITTLE_ENDIAN);
      off += 4;
      buf.putByte(off, (byte) '0');
      off += 1;
    }
    return off;
  }

  @Test
  void shouldRejectEveryTruncationOfJournalRecord() {
    final var appData =
        encodeRecords(List.of(new TestRecord(1, 2, 3, false, new byte[12], new byte[5])), 1L);
    final var journalBytes =
        encodeJournalRecord(5L, 1L, encodeApplicationEntry(3L, 1L, 1L, appData));

    for (int len = 0; len < journalBytes.capacity(); len++) {
      final var truncated = new UnsafeBuffer(journalBytes, 0, len);
      assertThatThrownBy(() -> JournalRecord.readFrom(truncated))
          .as("truncated journal record of length %d/%d", len, journalBytes.capacity())
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldRejectEveryTruncationOfApplicationRaftEntry() {
    final var appData =
        encodeRecords(List.of(new TestRecord(1, 2, 3, false, new byte[10], new byte[7])), 1L);
    final var raftBytes = encodeApplicationEntry(3L, 1L, 1L, appData);

    for (int len = 0; len < raftBytes.capacity(); len++) {
      final var truncated = new UnsafeBuffer(raftBytes, 0, len);
      assertThatThrownBy(() -> RaftEntry.readFrom(truncated))
          .as("truncated application Raft entry of length %d/%d", len, raftBytes.capacity())
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldRejectEveryTruncationOfConfigurationRaftEntry() {
    final var raftBytes =
        encodeConfigurationEntry(
            4L, 999L, List.of("node-0", "node-1"), List.of("node-0"), List.of("node-2", "node-3"));

    for (int len = 0; len < raftBytes.capacity(); len++) {
      final var truncated = new UnsafeBuffer(raftBytes, 0, len);
      assertThatThrownBy(() -> RaftEntry.readFrom(truncated))
          .as("truncated configuration Raft entry of length %d/%d", len, raftBytes.capacity())
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldRejectVersion5ConfigurationEntryWithFencedBlockShorterThanVersion5() {
    // given: a fenced entry of 4 bytes, so its incarnation would be read from the memberId after it
    final var buf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(buf, off, 9, 1, 8, 5);
    buf.putLong(off, 3L, LITTLE_ENDIAN);
    buf.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    off += writeHeader(buf, off, 16, 4, 8, 5);
    off += 16;
    off = writeRawMemberGroup(buf, off, 17, 0);
    off = writeRawMemberGroup(buf, off, 17, 0);
    off = writeRawMemberGroup(buf, off, 4, 1);
    final var entry = new UnsafeBuffer(buf, 0, off);

    // when, then
    assertThatThrownBy(() -> RaftEntry.readFrom(entry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("fenced entries of at least 8 bytes, but got 4 bytes");
  }

  @Test
  void shouldRejectEveryTruncationOfInitialRaftEntry() {
    final var raftBytes = encodeInitialEntry(4L);

    for (int len = 0; len < raftBytes.capacity(); len++) {
      final var truncated = new UnsafeBuffer(raftBytes, 0, len);
      assertThatThrownBy(() -> RaftEntry.readFrom(truncated))
          .as("truncated initial Raft entry of length %d/%d", len, raftBytes.capacity())
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldRejectEveryTruncationOfApplicationDataIncludingAlignmentPadding() {
    // Record 1: 1 byte metadata + 2 bytes value -> recordLength = 55, alignedLength = 56 (1 padding
    // byte)
    // Record 2: 3 bytes metadata + 4 bytes value -> recordLength = 59, alignedLength = 64 (5
    // padding bytes)
    final var appData =
        encodeRecords(
            List.of(
                new TestRecord(1, -1, 10, false, new byte[1], new byte[2]),
                new TestRecord(2, 1, 20, true, new byte[3], new byte[4])),
            1L);
    final int firstRecordAlignedLength = 56;

    for (int len = 1; len < appData.capacity(); len++) {
      final var truncated = new UnsafeBuffer(appData, 0, len);
      if (len == firstRecordAlignedLength) {
        // Exact aligned boundary is a valid 1-record prefix
        assertThat(readPositions(RawLogRecord.readFrom(truncated))).containsExactly(1L);
      } else {
        assertThatThrownBy(() -> readPositions(RawLogRecord.readFrom(truncated)))
            .as("truncated applicationData of length %d/%d", len, appData.capacity())
            .isInstanceOf(MalformedLogEntryException.class);
      }
    }
  }

  @Test
  void shouldSupportForwardCompatibleExtendedBlocksAndTrailingFields() {
    // given: RecordData (block 24, v5), RaftLogEntry (block 17, v9), ApplicationEntry (block 32,
    // v9)
    final var appData =
        encodeRecords(
            List.of(new TestRecord(77, -1, 555, false, new byte[] {1, 2}, new byte[] {3})), 9L);

    // ApplicationEntry with extended block (32 instead of 16) + 4 trailing bytes (e.g. new varData)
    final var appEntryBuf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(appEntryBuf, off, 32, 2, 8, 9);
    appEntryBuf.putLong(off, 9L, LITTLE_ENDIAN);
    appEntryBuf.putLong(off + 8, 9L, LITTLE_ENDIAN);
    off += 32;
    appEntryBuf.putInt(off, appData.capacity(), LITTLE_ENDIAN);
    off += 4;
    appEntryBuf.putBytes(off, appData, 0, appData.capacity());
    off += appData.capacity();
    appEntryBuf.putInt(off, 0xCAFEBABE, LITTLE_ENDIAN);
    off += 4;

    // RaftLogEntry with extended block (17 instead of 9)
    final var raftBuf = new ExpandableArrayBuffer();
    int rOff = 0;
    rOff += writeHeader(raftBuf, rOff, 17, 1, 8, 9);
    raftBuf.putLong(rOff, 11L, LITTLE_ENDIAN);
    raftBuf.putByte(rOff + 8, (byte) EntryType.ApplicationEntry.value());
    rOff += 17;
    raftBuf.putBytes(rOff, appEntryBuf, 0, off);
    rOff += off;

    // RecordData with extended block (24 instead of 16) + 8 trailing bytes
    final var journalBuf = new ExpandableArrayBuffer();
    int jOff = 0;
    jOff += writeHeader(journalBuf, jOff, 24, 2, 7, 5);
    journalBuf.putLong(jOff, 99L, LITTLE_ENDIAN);
    journalBuf.putLong(jOff + 8, 9L, LITTLE_ENDIAN);
    jOff += 24;
    journalBuf.putInt(jOff, rOff, LITTLE_ENDIAN);
    jOff += 4;
    journalBuf.putBytes(jOff, raftBuf, 0, rOff);
    jOff += rOff;
    journalBuf.putLong(jOff, 0x1122334455667788L, LITTLE_ENDIAN);
    jOff += 8;

    // when
    final var journal = JournalRecord.readFrom(new UnsafeBuffer(journalBuf, 0, jOff));
    final var raft = journal.readRaftEntry();
    final var positions = readPositions(raft.records());

    // then
    assertThat(journal.index()).isEqualTo(99L);
    assertThat(journal.asqn()).isEqualTo(9L);
    assertThat(raft.term()).isEqualTo(11L);
    assertThat(positions).containsExactly(9L);
  }

  @Test
  void shouldSupportBackwardCompatibleConfigurationEntryV1WithoutOldMembers() {
    // given: ConfigurationEntry version 1 (only newMembers, no oldMembers group)
    final var buffer = encodeRawConfigEntryV1();

    // when
    final var entry = RaftEntry.readFrom(buffer);

    // then
    assertThat(entry)
        .isEqualTo(
            new RaftEntry.Configuration(
                3L,
                7777L,
                List.of(new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 555L, "0")),
                List.of()));
  }

  @Test
  void shouldSupportBackwardCompatibleLogEntryDescriptorV0() {
    // given: version=0 uses 16-bit metadata length
    final var buf = new ExpandableArrayBuffer();
    final int message = DataFrameDescriptor.messageOffset(0);
    buf.putShort(LogEntryDescriptor.versionOffset(message), (short) 0, LITTLE_ENDIAN);
    LogEntryDescriptor.setPosition(buf, message, 55L);
    LogEntryDescriptor.setSourceEventPosition(buf, message, -1L);
    LogEntryDescriptor.setKey(buf, message, 12L);
    LogEntryDescriptor.setTimestamp(buf, message, 900L);
    // put garbage in high 2 bytes of the 4-byte metadataLength slot; v0 must only read low 2 bytes
    buf.putInt(LogEntryDescriptor.metadataLengthOffset(message), 0x7FFF_0004, LITTLE_ENDIAN);
    final int recordLength =
        DataFrameDescriptor.framedLength(LogEntryDescriptor.headerLength(4) + 3);
    DataFrameDescriptor.write(buf, 0, recordLength);
    final int aligned = DataFrameDescriptor.alignedLength(recordLength);
    buf.checkLimit(aligned);

    // when
    final var captured = new ArrayList<CapturedRecord>();
    try (var cursor = RawLogRecord.readFrom(new UnsafeBuffer(buf, 0, aligned))) {
      for (RawLogRecord r; (r = cursor.next()) != null; ) {
        captured.add(CapturedRecord.of(r));
      }
    }

    // then
    assertThat(captured).hasSize(1);
    assertThat(captured.getFirst().version()).isEqualTo((short) 0);
    assertThat(captured.getFirst().position()).isEqualTo(55L);
    assertThat(captured.getFirst().metadata()).hasSize(4);
    assertThat(captured.getFirst().value()).hasSize(3);
  }

  @Test
  void shouldAllowEarlyStopAndCloseWithoutReadingLaterRecords() {
    // given: 2 valid records followed by truncated garbage; stopping after record 2 must not touch
    // it
    final var validTwo =
        encodeRecords(
            List.of(
                new TestRecord(1, -1, 10, false, new byte[4], new byte[4]),
                new TestRecord(2, 1, 20, false, new byte[4], new byte[4])),
            10L);
    final var withTrailingGarbage = new ExpandableArrayBuffer();
    withTrailingGarbage.putBytes(0, validTwo, 0, validTwo.capacity());
    withTrailingGarbage.putInt(validTwo.capacity(), 99999, LITTLE_ENDIAN);
    final var appData = new UnsafeBuffer(withTrailingGarbage, 0, validTwo.capacity() + 4);
    final var raftEntry = encodeApplicationEntry(4L, 10L, 11L, appData);
    final var journalRecord = encodeJournalRecord(1L, 10L, raftEntry);

    // when: stop after reading 2 records through each layer's cursor, and verify close() yields
    // null
    for (final var cursor :
        List.of(
            RawLogRecord.readFrom(appData),
            RaftEntry.readFrom(raftEntry).records(),
            JournalRecord.readFrom(journalRecord).readRaftEntry().records())) {
      final var positions = new ArrayList<Long>();
      try (cursor) {
        for (RawLogRecord record; (record = cursor.next()) != null; ) {
          positions.add(record.position());
          if (positions.size() == 2) {
            break;
          }
        }
      }
      assertThat(positions).containsExactly(10L, 11L);
      assertThat(cursor.next()).isNull();
    }

    // and failing on record 3 does not advance past the malformed byte
    try (var cursor = RawLogRecord.readFrom(appData)) {
      assertThat(cursor.next()).isNotNull();
      assertThat(cursor.next()).isNotNull();
      assertThatThrownBy(cursor::next).isInstanceOf(MalformedLogEntryException.class);
      assertThatThrownBy(cursor::next).isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldRejectMetadataLengthIntegerOverflow() {
    // given: metadataLength = Integer.MAX_VALUE would overflow HEADER_LENGTH + headerLength(meta)
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 10, false, new byte[4], new byte[4])), 1L);
    final int message = DataFrameDescriptor.messageOffset(0);
    LogEntryDescriptor.setMetadataLength(appData, message, Integer.MAX_VALUE);

    // when, then
    assertThatThrownBy(() -> readPositions(RawLogRecord.readFrom(appData)))
        .isInstanceOf(MalformedLogEntryException.class);
  }

  @Test
  void shouldRejectNegativeAndTooSmallAndOverflowingRecordLengths() {
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 10, false, new byte[4], new byte[4])), 1L);

    for (final int badLength : new int[] {Integer.MIN_VALUE, -1, 0, 51, Integer.MAX_VALUE - 3}) {
      appData.putInt(DataFrameDescriptor.lengthOffset(0), badLength, LITTLE_ENDIAN);
      assertThatThrownBy(() -> readPositions(RawLogRecord.readFrom(appData)))
          .as("bad recordLength=%d", badLength)
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldRejectNegativeMetadataLength() {
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 10, false, new byte[4], new byte[4])), 1L);
    LogEntryDescriptor.setMetadataLength(appData, DataFrameDescriptor.messageOffset(0), -1);

    assertThatThrownBy(() -> readPositions(RawLogRecord.readFrom(appData)))
        .isInstanceOf(MalformedLogEntryException.class);
  }

  @Test
  void shouldRejectMetadataLengthExceedingRecordPayload() {
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 10, false, new byte[4], new byte[4])), 1L);
    LogEntryDescriptor.setMetadataLength(appData, DataFrameDescriptor.messageOffset(0), 9);

    assertThatThrownBy(() -> readPositions(RawLogRecord.readFrom(appData)))
        .isInstanceOf(MalformedLogEntryException.class);
  }

  @Test
  void shouldRejectUnknownRaftEntryType() {
    final var raftBytes = encodeInitialEntry(1L);
    raftBytes.putByte(8 + 8, (byte) 9);

    assertThatThrownBy(() -> RaftEntry.readFrom(raftBytes))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected a Raft entry of type 0, 1 or 2, but got type 9");
  }

  @Test
  void shouldReadUnknownRaftEntryTypeFromNewerSchemaVersionAsUnknownWithNoRecords() {
    // given: an entry of an undefined type written by a newer schema version, followed by its body
    final var initialEntry = encodeInitialEntry(7L);
    initialEntry.putByte(RAFT_LOG_ENTRY_TYPE_OFFSET, (byte) 9);
    initialEntry.putShort(RAFT_LOG_ENTRY_VERSION_OFFSET, NEWER_SCHEMA_VERSION, LITTLE_ENDIAN);
    final var raftBytes = withTrailingByte(initialEntry);
    final var reader = new RaftEntryReader();

    // when
    final var entry = (RaftEntry.Unknown) reader.read(raftBytes);
    final var empty = reader.read(initialEntry);
    final var records = reader.readRecords(raftBytes);

    // then
    assertThat(entry)
        .isEqualTo(new RaftEntry.Unknown(7L, (short) 9, new UnsafeBuffer(new byte[] {0})));
    raftBytes.byteArray()[RAFT_LOG_ENTRY_LENGTH] = 42;
    assertThat(entry.data().getByte(0)).isEqualTo((byte) 42);
    assertThat(empty)
        .isEqualTo(new RaftEntry.Unknown(7L, (short) 9, new UnsafeBuffer(new byte[0])));
    assertThat(readPositions(records)).isEmpty();
    assertThat(readPositions(entry.records())).isEmpty();
  }

  @Test
  void shouldRejectUnknownRaftEntryTypeForKnownSchemaVersions() {
    // given: type 9 is undefined at the current schema version
    final var raftBytes = encodeInitialEntry(7L);
    raftBytes.putByte(RAFT_LOG_ENTRY_TYPE_OFFSET, (byte) 9);
    final var reader = new RaftEntryReader();

    // when, then
    assertThatThrownBy(() -> reader.read(raftBytes))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected a Raft entry of type 0, 1 or 2, but got type 9");
    assertThatThrownBy(() -> reader.readRecords(raftBytes))
        .isInstanceOf(MalformedLogEntryException.class);
  }

  @Test
  void shouldRejectNullRaftEntryTypeEvenForNewerSchemaVersions() {
    // given
    final var raftBytes = encodeInitialEntry(7L);
    raftBytes.putByte(RAFT_LOG_ENTRY_TYPE_OFFSET, (byte) EntryType.NULL_VAL.value());
    raftBytes.putShort(RAFT_LOG_ENTRY_VERSION_OFFSET, NEWER_SCHEMA_VERSION, LITTLE_ENDIAN);
    final var reader = new RaftEntryReader();

    // when, then
    assertThatThrownBy(() -> reader.read(raftBytes)).isInstanceOf(MalformedLogEntryException.class);
    assertThatThrownBy(() -> reader.readRecords(raftBytes))
        .isInstanceOf(MalformedLogEntryException.class);
  }

  @Test
  void shouldRejectWrongSchemaOrTemplate() {
    final var raftBytes = encodeInitialEntry(1L);
    assertThatThrownBy(() -> JournalRecord.readFrom(raftBytes))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage(
            "Expected a journal record (schema 7, template 2), but got schema 8, template 1");
  }

  @Test
  void shouldRejectBlocksShorterThanVersion0Fields() {
    // given: each message advertises one byte less than its version 0 fixed fields need
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 10, false, new byte[4], new byte[4])), 1L);
    final var journalRecord =
        encodeJournalRecord(1L, 1L, encodeApplicationEntry(2L, 1L, 1L, appData));
    journalRecord.putShort(0, (short) 15, LITTLE_ENDIAN);
    final var raftLogEntry = encodeInitialEntry(2L);
    raftLogEntry.putShort(0, (short) 8, LITTLE_ENDIAN);
    final var applicationEntry = encodeApplicationEntry(2L, 1L, 1L, appData);
    applicationEntry.putShort(RAFT_LOG_ENTRY_LENGTH, (short) 15, LITTLE_ENDIAN);
    final var configurationEntry = encodeConfigurationEntry(2L, 3L, List.of("0"), List.of());
    configurationEntry.putShort(RAFT_LOG_ENTRY_LENGTH, (short) 7, LITTLE_ENDIAN);

    // when, then
    assertThatThrownBy(() -> JournalRecord.readFrom(journalRecord))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected the journal record's block length to be at least 16, but got 15");
    assertThatThrownBy(() -> RaftEntry.readFrom(raftLogEntry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected the Raft entry's block length to be at least 9, but got 8");
    assertThatThrownBy(() -> RaftEntry.readFrom(applicationEntry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected the application entry's block length to be at least 16, but got 15");
    assertThatThrownBy(() -> RaftEntry.readFrom(configurationEntry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected the configuration entry's block length to be at least 8, but got 7");
  }

  @Test
  void shouldRejectNonEmptyMemberBlocksShorterThanVersion0Fields() {
    // given: member blocks of 8 bytes cannot hold the type (1 byte) and updated (8 bytes) fields
    final var shortNewMembers = encodeRawConfigEntry(4, 8, 1, 9, 0);
    final var shortOldMembers = encodeRawConfigEntry(4, 9, 1, 8, 1);

    // when, then
    assertThatThrownBy(() -> RaftEntry.readFrom(shortNewMembers))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage(
            "Expected configuration entry's newMembers entries of at least 9 bytes, but got 8"
                + " bytes");
    assertThatThrownBy(() -> RaftEntry.readFrom(shortOldMembers))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage(
            "Expected configuration entry's oldMembers entries of at least 9 bytes, but got 8"
                + " bytes");
  }

  @Test
  void shouldRejectApplicationDataLengthThatOmitsLaterRecords() {
    // given: two records, but the application data length only covers the first aligned record
    final var appData =
        encodeRecords(
            List.of(
                new TestRecord(1, -1, 10, false, new byte[1], new byte[2]),
                new TestRecord(2, 1, 20, false, new byte[3], new byte[4])),
            1L);
    final var raftBytes = encodeApplicationEntry(3L, 1L, 2L, appData);
    final int applicationDataLengthOffset =
        RAFT_LOG_ENTRY_LENGTH + MessageHeaderEncoder.ENCODED_LENGTH + 16;
    raftBytes.putInt(applicationDataLengthOffset, 56, LITTLE_ENDIAN);

    // when, then
    assertThatThrownBy(() -> RaftEntry.readFrom(raftBytes))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("application entry (version 6) to end at byte");
  }

  @Test
  void shouldRejectTrailingBytesForKnownSchemaVersions() {
    // given
    final var appData =
        encodeRecords(List.of(new TestRecord(1, -1, 10, false, new byte[4], new byte[4])), 1L);
    final var raftBytes = encodeApplicationEntry(3L, 1L, 1L, appData);
    final var journalRecord = withTrailingByte(encodeJournalRecord(1L, 1L, raftBytes));
    final var applicationEntry = withTrailingByte(raftBytes);
    final var configurationEntry =
        withTrailingByte(encodeConfigurationEntry(2L, 3L, List.of("0"), List.of("1")));
    final var configurationEntryV1 = withTrailingByte(encodeRawConfigEntryV1());
    final var initialEntry = withTrailingByte(encodeInitialEntry(2L));

    // when, then
    assertThatThrownBy(() -> JournalRecord.readFrom(journalRecord))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("journal record (version 2) to end at byte");
    assertThatThrownBy(() -> RaftEntry.readFrom(applicationEntry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("application entry (version 6) to end at byte");
    assertThatThrownBy(() -> RaftEntry.readFrom(configurationEntry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("configuration entry (version 6) to end at byte");
    assertThatThrownBy(() -> RaftEntry.readFrom(configurationEntryV1))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("configuration entry (version 1) to end at byte");
    assertThatThrownBy(() -> RaftEntry.readFrom(initialEntry))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("initial entry (version 6) to end at byte");
  }

  @Test
  void shouldAcceptTrailingBytesForNewerSchemaVersions() {
    // given: configuration and initial entries written by a newer schema version
    final var configurationEntry =
        withTrailingByte(encodeRawConfigEntry(NEWER_SCHEMA_VERSION, 17, 1, 17, 0));
    final var initialEntry = encodeInitialEntry(2L);
    initialEntry.putShort(6, NEWER_SCHEMA_VERSION, LITTLE_ENDIAN);

    // when, then
    assertThat(RaftEntry.readFrom(configurationEntry))
        .isEqualTo(
            new RaftEntry.Configuration(
                3L,
                7777L,
                List.of(new RaftEntry.Member(RaftEntry.MemberType.INACTIVE, 0L, "0")),
                List.of()));
    assertThat(RaftEntry.readFrom(withTrailingByte(initialEntry)))
        .isEqualTo(new RaftEntry.Initial(2L));
  }

  @Test
  void shouldRejectUnknownMemberTypesForKnownSchemaVersions() {
    // given: member type 99 is not defined by the current configuration entry schema (version 5)
    final var unknownNew = encodeRawConfigEntryWithTypes(5, 99, MemberType.ACTIVE.value());
    final var unknownOld = encodeRawConfigEntryWithTypes(5, MemberType.ACTIVE.value(), 98);

    // when, then
    assertThatThrownBy(() -> RaftEntry.readFrom(unknownNew))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected a valid configuration member type for version 5, but got 99");
    assertThatThrownBy(() -> RaftEntry.readFrom(unknownOld))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Expected a valid configuration member type for version 5, but got 98");
  }

  @Provide
  Arbitrary<List<TestRecord>> records() {
    final var record =
        Combinators.combine(
                Arbitraries.longs().between(-1, Long.MAX_VALUE / 2),
                Arbitraries.longs().between(-1, Long.MAX_VALUE / 2),
                Arbitraries.longs().between(0, Long.MAX_VALUE / 2),
                Arbitraries.of(true, false),
                Arbitraries.bytes().array(byte[].class).ofMinSize(0).ofMaxSize(40),
                Arbitraries.bytes().array(byte[].class).ofMinSize(0).ofMaxSize(120))
            .as(TestRecord::new);
    return record.list().ofMinSize(1).ofMaxSize(15);
  }

  private static List<Long> readPositions(final RawLogRecordCursor<RuntimeException> cursor) {
    final var positions = new ArrayList<Long>();
    try (cursor) {
      for (RawLogRecord record; (record = cursor.next()) != null; ) {
        positions.add(record.position());
      }
    }
    return positions;
  }

  private static DirectBuffer encodeRawConfigEntryV1() {
    final var buf = new ExpandableArrayBuffer();
    int off = 0;
    off += writeHeader(buf, off, 9, 1, 8, 1);
    buf.putLong(off, 3L, LITTLE_ENDIAN);
    buf.putByte(off + 8, (byte) EntryType.ConfigurationEntry.value());
    off += 9;
    off += writeHeader(buf, off, 8, 4, 8, 1);
    buf.putLong(off, 7777L, LITTLE_ENDIAN);
    off += 8;
    // newMembers group: blockLength=9, numInGroup=1
    buf.putShort(off, (short) 9, LITTLE_ENDIAN);
    buf.putByte(off + 2, (byte) 1);
    off += 3;
    buf.putByte(off, (byte) MemberType.ACTIVE.value());
    buf.putLong(off + 1, 555L, LITTLE_ENDIAN);
    off += 9;
    buf.putInt(off, 1, LITTLE_ENDIAN);
    off += 4;
    buf.putByte(off, (byte) '0');
    off += 1;
    return new UnsafeBuffer(buf, 0, off);
  }

  private static DirectBuffer withTrailingByte(final DirectBuffer buffer) {
    final var extended = new UnsafeBuffer(new byte[buffer.capacity() + 1]);
    extended.putBytes(0, buffer, 0, buffer.capacity());
    return extended;
  }

  private static int writeHeader(
      final MutableDirectBuffer buffer,
      final int offset,
      final int blockLength,
      final int templateId,
      final int schemaId,
      final int version) {
    final var header = new MessageHeaderEncoder();
    header
        .wrap(buffer, offset)
        .blockLength(blockLength)
        .templateId(templateId)
        .schemaId(schemaId)
        .version(version);
    return header.encodedLength();
  }

  private static MutableDirectBuffer encodeJournalRecord(
      final long index, final long asqn, final DirectBuffer raftEntry) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var encoder = new RecordDataEncoder();
    encoder
        .wrapAndApplyHeader(buffer, 0, header)
        .index(index)
        .asqn(asqn)
        .putData(raftEntry, 0, raftEntry.capacity());
    return new UnsafeBuffer(buffer, 0, header.encodedLength() + encoder.encodedLength());
  }

  private static MutableDirectBuffer encodeApplicationEntry(
      final long term,
      final long lowestAsqn,
      final long highestAsqn,
      final DirectBuffer applicationData) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(term).type(EntryType.ApplicationEntry);
    final int appOffset = header.encodedLength() + raftEncoder.encodedLength();
    final var appEncoder = new ApplicationEntryEncoder();
    appEncoder
        .wrapAndApplyHeader(buffer, appOffset, header)
        .lowestAsqn(lowestAsqn)
        .highestAsqn(highestAsqn)
        .putApplicationData(applicationData, 0, applicationData.capacity());
    return new UnsafeBuffer(
        buffer, 0, appOffset + header.encodedLength() + appEncoder.encodedLength());
  }

  private static MutableDirectBuffer encodeConfigurationEntry(
      final long term,
      final long timestamp,
      final List<String> newMembers,
      final List<String> oldMembers) {
    return encodeConfigurationEntry(term, timestamp, newMembers, oldMembers, List.of());
  }

  private static MutableDirectBuffer encodeConfigurationEntry(
      final long term,
      final long timestamp,
      final List<String> newMembers,
      final List<String> oldMembers,
      final List<String> fenced) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(term).type(EntryType.ConfigurationEntry);
    final int cfgOffset = header.encodedLength() + raftEncoder.encodedLength();
    final var cfgEncoder = new ConfigurationEntryEncoder();
    cfgEncoder.wrapAndApplyHeader(buffer, cfgOffset, header).timestamp(timestamp);
    final var newEnc = cfgEncoder.newMembersCount(newMembers.size());
    for (final var member : newMembers) {
      final var bytes = member.getBytes(StandardCharsets.UTF_8);
      newEnc.next().type(MemberType.ACTIVE).updated(timestamp).putMemberId(bytes, 0, bytes.length);
    }
    final var oldEnc = cfgEncoder.oldMembersCount(oldMembers.size());
    for (final var member : oldMembers) {
      final var bytes = member.getBytes(StandardCharsets.UTF_8);
      oldEnc.next().type(MemberType.ACTIVE).updated(timestamp).putMemberId(bytes, 0, bytes.length);
    }
    final var fencedEnc = cfgEncoder.fencedCount(fenced.size());
    for (final var member : fenced) {
      final var bytes = member.getBytes(StandardCharsets.UTF_8);
      fencedEnc.next().incarnation(1L).putMemberId(bytes, 0, bytes.length);
    }
    return new UnsafeBuffer(
        buffer, 0, cfgOffset + header.encodedLength() + cfgEncoder.encodedLength());
  }

  private static MutableDirectBuffer encodeInitialEntry(final long term) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(term).type(EntryType.InitialEntry);
    return new UnsafeBuffer(buffer, 0, header.encodedLength() + raftEncoder.encodedLength());
  }

  private static MutableDirectBuffer encodeRecords(
      final List<TestRecord> records, final long firstPosition) {
    final var buffer = new ExpandableArrayBuffer();
    int offset = 0;
    for (int i = 0; i < records.size(); i++) {
      final var r = records.get(i);
      final int message = DataFrameDescriptor.messageOffset(offset);
      LogEntryDescriptor.setVersion(buffer, message);
      LogEntryDescriptor.skipProcessing(buffer, message, r.skipProcessing());
      LogEntryDescriptor.zeroReserved(buffer, message);
      LogEntryDescriptor.setPosition(buffer, message, firstPosition + i);
      LogEntryDescriptor.setSourceEventPosition(buffer, message, r.sourceRecordPosition());
      LogEntryDescriptor.setKey(buffer, message, r.key());
      LogEntryDescriptor.setTimestamp(buffer, message, r.timestamp());
      LogEntryDescriptor.setMetadataLength(buffer, message, r.metadata().length);
      buffer.putBytes(LogEntryDescriptor.metadataOffset(message), r.metadata());
      buffer.putBytes(LogEntryDescriptor.valueOffset(message, r.metadata().length), r.value());
      final int recordLength =
          DataFrameDescriptor.framedLength(
              LogEntryDescriptor.headerLength(r.metadata().length) + r.value().length);
      DataFrameDescriptor.write(buffer, offset, recordLength);
      offset += DataFrameDescriptor.alignedLength(recordLength);
    }
    buffer.checkLimit(offset);
    return new UnsafeBuffer(buffer, 0, offset);
  }

  record TestRecord(
      long key,
      long sourceRecordPosition,
      long timestamp,
      boolean skipProcessing,
      byte[] metadata,
      byte[] value) {}

  record CapturedRecord(
      short version,
      boolean shouldSkipProcessing,
      long position,
      long sourceRecordPosition,
      long key,
      long timestamp,
      byte[] metadata,
      byte[] value) {

    static CapturedRecord of(final RawLogRecord record) {
      final var meta = new byte[record.metadataLength()];
      record.metadataBuffer().getBytes(record.metadataOffset(), meta);
      final var val = new byte[record.valueLength()];
      record.valueBuffer().getBytes(record.valueOffset(), val);
      return new CapturedRecord(
          record.version(),
          record.shouldSkipProcessing(),
          record.position(),
          record.sourceRecordPosition(),
          record.key(),
          record.timestamp(),
          meta,
          val);
    }
  }
}
