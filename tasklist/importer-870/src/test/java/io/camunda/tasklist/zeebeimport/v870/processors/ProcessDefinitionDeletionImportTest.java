/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.zeebeimport.v870.processors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.tasklist.zeebeimport.common.ProcessDefinitionDeletionProcessor;
import io.camunda.tasklist.zeebeimport.v870.processors.es.ProcessZeebeRecordProcessorElasticSearch;
import io.camunda.tasklist.zeebeimport.v870.processors.os.ProcessZeebeRecordProcessorOpenSearch;
import io.camunda.tasklist.zeebeimport.v870.record.RecordImpl;
import io.camunda.tasklist.zeebeimport.v870.record.value.deployment.DeployedProcessImpl;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.action.delete.DeleteRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opensearch.client.opensearch.core.bulk.BulkOperation;

@ExtendWith(MockitoExtension.class)
class ProcessDefinitionDeletionImportTest {

  private static final long PROCESS_DEFINITION_KEY = 2251799813685249L;
  private static final String TASK_INDEX = "tasklist-task-8.5.0_";
  private static final String TASK_ID = "2251799813685300";

  // same deserialization settings as the importer's tasklistObjectMapper (JacksonConfig); exported
  // records carry fields such as "sequence" that RecordImpl does not map
  private final ObjectMapper objectMapper =
      new ObjectMapper()
          .disable(
              DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
              DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

  @Mock private ProcessDefinitionDeletionProcessor deletionProcessor;
  @InjectMocks private ProcessZeebeRecordProcessorElasticSearch elasticsearchProcessor;
  @InjectMocks private ProcessZeebeRecordProcessorOpenSearch openSearchProcessor;

  @BeforeEach
  void stubTaskDataOfProcessDefinition() {
    lenient()
        .when(
            deletionProcessor.createProcessDefinitionDeleteRequests(
                eq(String.valueOf(PROCESS_DEFINITION_KEY)), any()))
        .thenAnswer(
            invocation -> {
              final BiFunction<String, String, ?> deleteRequestBuilder = invocation.getArgument(1);
              return List.of(deleteRequestBuilder.apply(TASK_INDEX, TASK_ID));
            });
  }

  @ParameterizedTest(name = "{0} from broker {1}")
  @CsvSource({
    // brokers before draining deletion only write DELETED
    "DELETED, 8.7.47",
    "DELETED, 8.7.0",
    // unparsable broker version, exported as 0.0.0
    "DELETED, 0.0.0",
    // no broker version on the record
    "DELETED, ",
    // brokers with draining deletion write FULLY_DELETED once every partition has drained
    "FULLY_DELETED, 8.7.48",
    "FULLY_DELETED, 8.7.49",
  })
  void shouldDeleteTaskDataInElasticsearch(final String intent, final String brokerVersion)
      throws Exception {
    // given
    final var record = exportedProcessRecord(intent, brokerVersion);
    final var bulkRequest = new BulkRequest();

    // when
    elasticsearchProcessor.processDeploymentRecord(record, bulkRequest);

    // then
    assertThat(bulkRequest.requests())
        .singleElement()
        .isInstanceOfSatisfying(
            DeleteRequest.class,
            delete -> {
              assertThat(delete.index()).isEqualTo(TASK_INDEX);
              assertThat(delete.id()).isEqualTo(TASK_ID);
            });
  }

  @ParameterizedTest(name = "{0} from broker {1}")
  @CsvSource({
    // brokers with draining deletion write DELETED per partition while others still drain
    "DELETED, 8.7.48",
    "DELETED, 8.7.49",
    "DRAINING, 8.7.48",
    "DELETING, 8.7.48",
  })
  void shouldKeepTaskDataInElasticsearch(final String intent, final String brokerVersion)
      throws Exception {
    // given
    final var record = exportedProcessRecord(intent, brokerVersion);
    final var bulkRequest = new BulkRequest();

    // when
    elasticsearchProcessor.processDeploymentRecord(record, bulkRequest);

    // then
    assertThat(bulkRequest.requests()).isEmpty();
  }

  @ParameterizedTest(name = "{0} from broker {1}")
  @CsvSource({
    "DELETED, 8.7.47",
    "DELETED, 8.7.0",
    "DELETED, 0.0.0",
    "DELETED, ",
    "FULLY_DELETED, 8.7.48",
    "FULLY_DELETED, 8.7.49",
  })
  void shouldDeleteTaskDataInOpenSearch(final String intent, final String brokerVersion)
      throws Exception {
    // given
    final var record = exportedProcessRecord(intent, brokerVersion);
    final List<BulkOperation> operations = new ArrayList<>();

    // when
    openSearchProcessor.processDeploymentRecord(record, operations);

    // then
    assertThat(operations)
        .singleElement()
        .satisfies(
            operation -> {
              assertThat(operation.isDelete()).isTrue();
              assertThat(operation.delete().index()).isEqualTo(TASK_INDEX);
              assertThat(operation.delete().id()).isEqualTo(TASK_ID);
            });
  }

  @ParameterizedTest(name = "{0} from broker {1}")
  @CsvSource({
    "DELETED, 8.7.48",
    "DELETED, 8.7.49",
    "DRAINING, 8.7.48",
    "DELETING, 8.7.48",
  })
  void shouldKeepTaskDataInOpenSearch(final String intent, final String brokerVersion)
      throws Exception {
    // given
    final var record = exportedProcessRecord(intent, brokerVersion);
    final List<BulkOperation> operations = new ArrayList<>();

    // when
    openSearchProcessor.processDeploymentRecord(record, operations);

    // then
    assertThat(operations).isEmpty();
  }

  private RecordImpl<DeployedProcessImpl> exportedProcessRecord(
      final String intent, final String brokerVersion) throws Exception {
    final String brokerVersionField =
        brokerVersion == null ? "" : "\"brokerVersion\": \"%s\",".formatted(brokerVersion);
    final String json =
        """
        {
          "partitionId": 2,
          "position": 4294967361,
          "sourceRecordPosition": 4294967360,
          "key": %1$d,
          "timestamp": 1764770000000,
          "recordType": "EVENT",
          "valueType": "PROCESS",
          "intent": "%2$s",
          %3$s
          "recordVersion": 1,
          "rejectionType": "NULL_VAL",
          "rejectionReason": "",
          "authorizations": {},
          "operationReference": -1,
          "sequence": 7,
          "value": {
            "bpmnProcessId": "process",
            "version": 1,
            "processDefinitionKey": %1$d,
            "resourceName": "process.bpmn",
            "checksum": "dGVzdA==",
            "duplicate": false,
            "deploymentKey": 2251799813685248,
            "resource": "PGJwbW4vPg==",
            "tenantId": "<default>",
            "versionTag": ""
          }
        }"""
            .formatted(PROCESS_DEFINITION_KEY, intent, brokerVersionField);
    return objectMapper.readValue(json, new TypeReference<>() {});
  }
}
