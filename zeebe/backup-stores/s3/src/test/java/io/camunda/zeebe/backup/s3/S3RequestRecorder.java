/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import java.util.concurrent.ConcurrentLinkedQueue;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.interceptor.SdkExecutionAttribute;
import software.amazon.awssdk.http.SdkHttpRequest;

final class S3RequestRecorder implements ExecutionInterceptor {
  final ConcurrentLinkedQueue<SentRequest> requests = new ConcurrentLinkedQueue<>();

  @Override
  public void beforeTransmission(
      final Context.BeforeTransmission context, final ExecutionAttributes attributes) {
    requests.add(
        new SentRequest(
            attributes.getAttribute(SdkExecutionAttribute.OPERATION_NAME), context.httpRequest()));
  }

  record SentRequest(String operation, SdkHttpRequest http) {}
}
