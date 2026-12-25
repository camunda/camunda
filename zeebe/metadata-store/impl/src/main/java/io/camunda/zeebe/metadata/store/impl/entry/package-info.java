/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
/**
 * The log entry format of the meta store on Raft: one msgpack document for each committed write.
 * The classes in this package are its only schema.
 */
@NullMarked
package io.camunda.zeebe.metadata.store.impl.entry;

import org.jspecify.annotations.NullMarked;
