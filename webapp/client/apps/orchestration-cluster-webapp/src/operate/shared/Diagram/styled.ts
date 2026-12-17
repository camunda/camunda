/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import styled from 'styled-components';

const DiagramContainer = styled.div<{$isFullscreen?: boolean}>`
	height: 100%;
	width: 100%;
	position: relative;

	${({$isFullscreen}) =>
		$isFullscreen
			? `
    background-color: var(--cds-layer-01);
  `
			: ''}
`;

const DiagramCanvas = styled.div`
	position: absolute;
	height: 100%;
	width: 100%;
	left: 0;
	top: 0;
	min-height: 200px;

	.bjs-powered-by {
		display: none;
	}

	.op-highlighted.djs-shape .djs-visual > :nth-child(1) {
		stroke: var(--cds-background-brand) !important;
	}

	.op-selectable:hover {
		cursor: pointer;
	}

	.op-selectable:hover .djs-outline,
	.op-selected-frame .djs-outline {
		stroke-width: 2px;
		stroke: var(--cds-link-inverse);
	}

	.op-migration-diagrams & {
		.op-selectable.djs-connection:hover:not(:focus-visible) .djs-outline,
		.op-selected-frame.djs-connection:not(:focus-visible) .djs-outline {
			stroke: none;
		}

		.op-selectable.djs-connection:hover .djs-visual path,
		.op-selected.djs-connection .djs-visual path {
			stroke: var(--cds-link-inverse) !important;
		}

		.op-selectable.djs-connection:hover .djs-visual defs marker:first-child path,
		.op-selected.djs-connection .djs-visual defs marker:first-child path {
			fill: var(--cds-link-inverse) !important;
		}
	}

	.op-non-selectable {
		cursor: not-allowed;
	}

	.op-drilldown {
		user-select: none;
	}

	.op-drilldown-loading,
	.op-drilldown-loading * {
		cursor: wait;
	}

	.op-history-preview .djs-visual > :first-child {
		outline: 3px dashed var(--cds-focus);
		outline-offset: -3px;
	}

	.op-history-preview .djs-visual > rect:first-child {
		outline-offset: 6px;
		border-radius: 10px;
	}

	.op-selected .djs-visual {
		rect,
		circle,
		polygon {
			fill: var(--cds-highlight) !important;
		}
	}

	.djs-minimap {
		top: auto !important;
		bottom: calc(var(--cds-spacing-05) + 48px + var(--cds-spacing-02)) !important;
		right: var(--cds-spacing-05) !important;
		z-index: 10;
		background-color: var(--cds-layer-01) !important;
		border-color: var(--cds-border-subtle-01) !important;
	}

	.djs-minimap .map {
		width: 240px !important;
		height: 135px !important;
	}

	.djs-minimap .toggle:before {
		content: '' !important;
	}

	.djs-minimap:not(.open) .toggle {
		display: none;
	}

	.djs-minimap.open .overlay {
		background: var(--cds-layer-02) !important;
		opacity: 0.2;
	}

	.djs-minimap .viewport-dom {
		border-color: var(--cds-background-brand) !important;
	}
`;

export {DiagramContainer, DiagramCanvas};
