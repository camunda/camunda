/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import static io.camunda.exporter.utils.QueryJsonUtils.toNormalisedJson;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class IncidentUpdateTaskQueriesTest {
  @ParameterizedTest
  @MethodSource("pendingIncidentParams")
  void shouldCreatePendingIncidentsBatchQueryForElasticsearchQuery(
      final int partitionId,
      final IncidentQueueState queueState,
      final long exportedPosition,
      final String expected) {
    // given/when
    final var query =
        IncidentUpdateTaskQueries.createPendingIncidentsBatchQuery(
            partitionId, queueState, exportedPosition);

    // then
    final String json = toNormalisedJson(query.toElasticsearchQuery());

    assertThat(json).isEqualTo(expected);
  }

  @ParameterizedTest
  @MethodSource("pendingIncidentParams")
  void shouldCreatePendingIncidentsBatchQueryForOpenSearchQuery(
      final int partitionId,
      final IncidentQueueState queueState,
      final long exportedPosition,
      final String expected) {
    // given/when
    final var query =
        IncidentUpdateTaskQueries.createPendingIncidentsBatchQuery(
            partitionId, queueState, exportedPosition);

    // then
    final String json = toNormalisedJson(query.toOpenSearchQuery());

    assertThat(json).isEqualTo(expected);
  }

  static Stream<Arguments> pendingIncidentParams() {
    return Stream.of(
        Arguments.of(
            1,
            IncidentQueueState.none(),
            150L,
            """
            {
              "bool" : {
                "filter" : [ {
                  "bool" : {
                    "minimum_should_match" : "1",
                    "should" : [ {
                      "bool" : {
                        "filter" : [ {
                          "bool" : {
                            "minimum_should_match" : "1",
                            "should" : [ {
                              "bool" : {
                                "must_not" : [ {
                                  "exists" : {
                                    "field" : "storageOrdinal"
                                  }
                                } ]
                              }
                            }, {
                              "term" : {
                                "storageOrdinal" : {
                                  "value" : 0
                                }
                              }
                            } ]
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : -1,
                              "lte" : 150
                            }
                          }
                        } ]
                      }
                    }, {
                      "bool" : {
                        "filter" : [ {
                          "exists" : {
                            "field" : "storageOrdinal"
                          }
                        }, {
                          "bool" : {
                            "must_not" : [ {
                              "terms" : {
                                "storageOrdinal" : [ 0 ]
                              }
                            } ]
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : -1,
                              "lte" : 150
                            }
                          }
                        } ]
                      }
                    } ]
                  }
                }, {
                  "term" : {
                    "actionType" : {
                      "value" : "INCIDENT"
                    }
                  }
                }, {
                  "term" : {
                    "partitionId" : {
                      "value" : 1
                    }
                  }
                } ]
              }
            }"""),
        Arguments.of(
            2,
            IncidentQueueState.of(123L),
            200L,
            """
            {
              "bool" : {
                "filter" : [ {
                  "bool" : {
                    "minimum_should_match" : "1",
                    "should" : [ {
                      "bool" : {
                        "filter" : [ {
                          "bool" : {
                            "minimum_should_match" : "1",
                            "should" : [ {
                              "bool" : {
                                "must_not" : [ {
                                  "exists" : {
                                    "field" : "storageOrdinal"
                                  }
                                } ]
                              }
                            }, {
                              "term" : {
                                "storageOrdinal" : {
                                  "value" : 0
                                }
                              }
                            } ]
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : 123,
                              "lte" : 200
                            }
                          }
                        } ]
                      }
                    }, {
                      "bool" : {
                        "filter" : [ {
                          "exists" : {
                            "field" : "storageOrdinal"
                          }
                        }, {
                          "bool" : {
                            "must_not" : [ {
                              "terms" : {
                                "storageOrdinal" : [ 0 ]
                              }
                            } ]
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : -1,
                              "lte" : 200
                            }
                          }
                        } ]
                      }
                    } ]
                  }
                }, {
                  "term" : {
                    "actionType" : {
                      "value" : "INCIDENT"
                    }
                  }
                }, {
                  "term" : {
                    "partitionId" : {
                      "value" : 2
                    }
                  }
                } ]
              }
            }"""),
        Arguments.of(
            3,
            IncidentQueueState.of(123L, Map.of(1001, 50L, 1002, 75L)),
            300L,
            """
            {
              "bool" : {
                "filter" : [ {
                  "bool" : {
                    "minimum_should_match" : "1",
                    "should" : [ {
                      "bool" : {
                        "filter" : [ {
                          "bool" : {
                            "minimum_should_match" : "1",
                            "should" : [ {
                              "bool" : {
                                "must_not" : [ {
                                  "exists" : {
                                    "field" : "storageOrdinal"
                                  }
                                } ]
                              }
                            }, {
                              "term" : {
                                "storageOrdinal" : {
                                  "value" : 0
                                }
                              }
                            } ]
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : 123,
                              "lte" : 300
                            }
                          }
                        } ]
                      }
                    }, {
                      "bool" : {
                        "filter" : [ {
                          "term" : {
                            "storageOrdinal" : {
                              "value" : 1001
                            }
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : 50,
                              "lte" : 300
                            }
                          }
                        } ]
                      }
                    }, {
                      "bool" : {
                        "filter" : [ {
                          "term" : {
                            "storageOrdinal" : {
                              "value" : 1002
                            }
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : 75,
                              "lte" : 300
                            }
                          }
                        } ]
                      }
                    }, {
                      "bool" : {
                        "filter" : [ {
                          "exists" : {
                            "field" : "storageOrdinal"
                          }
                        }, {
                          "bool" : {
                            "must_not" : [ {
                              "terms" : {
                                "storageOrdinal" : [ 0, 1001, 1002 ]
                              }
                            } ]
                          }
                        }, {
                          "range" : {
                            "position" : {
                              "gt" : -1,
                              "lte" : 300
                            }
                          }
                        } ]
                      }
                    } ]
                  }
                }, {
                  "term" : {
                    "actionType" : {
                      "value" : "INCIDENT"
                    }
                  }
                }, {
                  "term" : {
                    "partitionId" : {
                      "value" : 3
                    }
                  }
                } ]
              }
            }"""));
  }
}
