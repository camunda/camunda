/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util.client;

import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.value.comment.CommentRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.CommentIntent;
import io.camunda.zeebe.protocol.record.value.CommentRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.function.Function;

public final class CommentClient {

  private static final Function<Long, Record<CommentRecordValue>> SUCCESS_EXPECTATION =
      position ->
          RecordingExporter.commentRecords(CommentIntent.CREATED)
              .withSourceRecordPosition(position)
              .getFirst();

  private static final Function<Long, Record<CommentRecordValue>> REJECTION_EXPECTATION =
      position ->
          RecordingExporter.commentRecords()
              .onlyCommandRejections()
              .withIntent(CommentIntent.CREATE)
              .withSourceRecordPosition(position)
              .getFirst();

  private final CommandWriter writer;
  private final CommentRecord record = new CommentRecord();
  private Function<Long, Record<CommentRecordValue>> expectation = SUCCESS_EXPECTATION;

  public CommentClient(final CommandWriter writer) {
    this.writer = writer;
  }

  public CommentClient ofProcessInstance(final long processInstanceKey) {
    record.setProcessInstanceKey(processInstanceKey);
    return this;
  }

  public CommentClient withContent(final String content) {
    record.setContent(content);
    return this;
  }

  public CommentClient expectRejection() {
    expectation = REJECTION_EXPECTATION;
    return this;
  }

  public Record<CommentRecordValue> create() {
    return expectation.apply(
        writer.writeCommand(CommentIntent.CREATE, record, TenantOwned.DEFAULT_TENANT_IDENTIFIER));
  }

  public Record<CommentRecordValue> create(final String username) {
    return expectation.apply(
        writer.writeCommand(
            CommentIntent.CREATE, username, record, TenantOwned.DEFAULT_TENANT_IDENTIFIER));
  }

  public Record<CommentRecordValue> create(final AuthInfo authorizations) {
    return expectation.apply(writer.writeCommand(CommentIntent.CREATE, record, authorizations));
  }
}
