/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer;

import io.camunda.zeebe.model.bpmn.instance.BoundaryEvent;
import io.camunda.zeebe.model.bpmn.instance.EventDefinition;
import io.camunda.zeebe.model.bpmn.instance.FlowNode;
import io.camunda.zeebe.model.bpmn.instance.IntermediateCatchEvent;
import io.camunda.zeebe.model.bpmn.instance.IntermediateThrowEvent;
import io.camunda.zeebe.model.bpmn.instance.LinkEventDefinition;
import io.camunda.zeebe.model.bpmn.instance.Process;
import io.camunda.zeebe.model.bpmn.instance.SequenceFlow;
import io.camunda.zeebe.model.bpmn.instance.StartEvent;
import io.camunda.zeebe.model.bpmn.instance.SubProcess;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.camunda.bpm.model.xml.ModelInstance;
import org.camunda.bpm.model.xml.instance.ModelElementInstance;
import org.jspecify.annotations.NullMarked;

/**
 * The stage graph of a case: for each stage, the stages the case can enter directly after it.
 *
 * <p>The walk runs on the top-level flow of the process. It starts at the outgoing sequence flows
 * of a stage and of the boundary events attached to it, passes through every element that is not a
 * stage, and stops at each stage it reaches. A link throw event continues at the link catch event
 * with the same name. Loops stay in the graph. Associations, such as compensation handlers, are not
 * followed.
 */
@NullMarked
final class CaseStageGraph {

  private final Set<String> stageIds;
  private final Map<String, List<FlowNode>> targetsBySourceId = new HashMap<>();
  private final Map<String, List<BoundaryEvent>> boundaryEventsByHostId = new HashMap<>();
  private final Map<String, IntermediateCatchEvent> linkCatchByName = new HashMap<>();
  private final List<StartEvent> startEvents = new ArrayList<>();

  /**
   * @param stageIds the ids of the stages of the process
   */
  CaseStageGraph(final Set<String> stageIds) {
    this.stageIds = stageIds;
  }

  /**
   * Indexes the top-level elements of the process. Call once after construction, before any query.
   *
   * @param process the process whose top-level elements form the graph
   */
  void indexTopLevelFlow(final Process process) {
    for (final ModelElementInstance child : directChildren(process)) {
      // edges are resolved by the source and target of a flow, as SequenceFlowTransformer does
      if (child instanceof final SequenceFlow flow) {
        targetsBySourceId
            .computeIfAbsent(flow.getSource().getId(), id -> new ArrayList<>())
            .add(flow.getTarget());
      } else if (child instanceof final BoundaryEvent boundaryEvent) {
        boundaryEventsByHostId
            .computeIfAbsent(boundaryEvent.getAttachedTo().getId(), id -> new ArrayList<>())
            .add(boundaryEvent);
      } else if (child instanceof final IntermediateCatchEvent catchEvent) {
        linkName(catchEvent.getEventDefinitions())
            .ifPresent(name -> linkCatchByName.put(name, catchEvent));
      } else if (child instanceof final StartEvent startEvent) {
        startEvents.add(startEvent);
      }
    }
  }

  /**
   * The direct children of an element that have an id, in document order. Stage order and edge
   * order depend on document order, and {@code getChildElementsByType} groups the children by
   * element type, so the DOM order is read and each id is resolved through the public {@link
   * ModelInstance#getModelElementById}.
   */
  static List<ModelElementInstance> directChildren(final ModelElementInstance parent) {
    final ModelInstance model = parent.getModelInstance();
    return parent.getDomElement().getChildElements().stream()
        .map(child -> child.getAttribute("id"))
        .filter(Objects::nonNull)
        .map(model::<ModelElementInstance>getModelElementById)
        .filter(Objects::nonNull)
        .toList();
  }

  /**
   * The stages the case can enter directly after the given stage. An event sub-process stage is
   * never entered by a flow, so it has no next stages.
   */
  List<String> nextStageIds(final SubProcess stage) {
    if (stage.triggeredByEvent()) {
      return List.of();
    }
    return reachedStageIds(successors(stage));
  }

  /** The stages reached from the top-level start events. */
  List<String> startStageIds() {
    final List<FlowNode> firstNodes = new ArrayList<>();
    startEvents.forEach(startEvent -> firstNodes.addAll(successors(startEvent)));
    return reachedStageIds(firstNodes);
  }

  /**
   * The nodes one step after the given node: its sequence flow targets, then the boundary events
   * attached to it, then, for a link throw event, the link catch event with the same name.
   */
  private List<FlowNode> successors(final FlowNode node) {
    final List<FlowNode> successors =
        new ArrayList<>(targetsBySourceId.getOrDefault(node.getId(), List.of()));
    successors.addAll(boundaryEventsByHostId.getOrDefault(node.getId(), List.of()));
    if (node instanceof final IntermediateThrowEvent throwEvent) {
      linkName(throwEvent.getEventDefinitions())
          .map(linkCatchByName::get)
          .ifPresent(successors::add);
    }
    return successors;
  }

  /**
   * Breadth-first walk from the given nodes. Each stage reached is recorded once, in discovery
   * order, and not expanded. The visited set ends cycles of elements that are not stages.
   */
  private List<String> reachedStageIds(final List<FlowNode> initialNodes) {
    final Deque<FlowNode> queue = new ArrayDeque<>(initialNodes);
    final Set<String> visited = new HashSet<>();
    final Set<String> reached = new LinkedHashSet<>();
    while (!queue.isEmpty()) {
      final FlowNode node = queue.removeFirst();
      if (visited.contains(node.getId())) {
        continue;
      }
      visited.add(node.getId());
      if (stageIds.contains(node.getId())) {
        reached.add(node.getId());
      } else {
        queue.addAll(successors(node));
      }
    }
    return List.copyOf(reached);
  }

  /** The name of the first link event definition, if any. */
  private static Optional<String> linkName(final Collection<EventDefinition> eventDefinitions) {
    return eventDefinitions.stream()
        .filter(LinkEventDefinition.class::isInstance)
        .map(LinkEventDefinition.class::cast)
        .map(LinkEventDefinition::getName)
        .filter(Objects::nonNull)
        .findFirst();
  }
}
