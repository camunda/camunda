/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import styled from 'styled-components';
import {styles} from '@carbon/type';
import {Button} from '@carbon/react';

const Container = styled.section`
	height: 100%;
	display: flex;
	flex-direction: column;
	min-height: 0;
`;

const Header = styled.header`
	display: flex;
	flex-direction: column;
	max-height: calc(100% * 2 / 3);
	overflow-y: auto;
	gap: var(--cds-spacing-02);
	padding: 0 var(--cds-spacing-05) var(--cds-spacing-02);
	border-bottom: 1px solid var(--cds-border-subtle-01);
`;

const HeadingRow = styled.div`
	display: flex;
	flex-wrap: wrap;
	align-items: center;
	column-gap: var(--cds-spacing-03);
`;

const BackButton = styled(Button)`
	&& {
		margin-left: calc(-1 * var(--cds-spacing-05));
		padding-inline-end: var(--cds-spacing-05);
		gap: var(--cds-spacing-03);
	}

	&& .cds--btn__icon {
		position: static;
		order: -1;
		margin: 0;
	}
`;

const Title = styled.h3`
	${styles.headingCompact01};
	overflow-wrap: anywhere;

	&:focus {
		outline: none;
	}

	&:focus-visible {
		outline: 2px solid var(--cds-focus);
	}
`;

const InlineCode = styled.code`
	padding: var(--cds-spacing-01) var(--cds-spacing-02);
	border-radius: 4px;
	background-color: var(--cds-layer-accent-01);
	font-family: var(--cds-code-01-font-family);
	font-size: 0.85em;
`;

const Facts = styled.dl`
	display: flex;
	flex-wrap: wrap;
	gap: var(--cds-spacing-02) var(--cds-spacing-06);
	${styles.bodyCompact01};

	> div {
		display: grid;
		grid-template-columns: max-content minmax(0, 1fr);
		align-items: center;
		column-gap: var(--cds-spacing-03);
		min-width: 0;
		overflow-wrap: anywhere;
	}

	> div:last-child {
		flex: 1 1 14rem;
	}

	dt {
		color: var(--cds-text-secondary);
	}
`;

const Count = styled.p`
	${styles.helperText01};
	margin-inline-start: auto;
	color: var(--cds-text-secondary);
`;

const HeaderNote = styled.p`
	display: flex;
	flex-direction: column;
	${styles.helperText01};
	color: var(--cds-text-secondary);
`;

const GapHeading = styled.span`
	display: inline-flex;
	align-items: center;
	gap: var(--cds-spacing-02);

	svg {
		fill: var(--cds-support-info);
	}
`;

const FilterControls = styled.div`
	display: flex;
	flex-wrap: wrap;
	align-items: center;
	gap: var(--cds-spacing-03);
`;

const FilterChip = styled.span`
	display: inline-flex;
	align-items: center;
	min-width: 0;
`;

const ScrollContainer = styled.div`
	position: relative;
	flex: 1 0 0;
	min-height: 0;
	overflow: auto;
	container-type: inline-size;
	background-color: var(--cds-layer);

	.cds--data-table-content {
		overflow-x: visible;
	}

	thead {
		position: sticky;
		top: 0;
		z-index: 2;
	}

	th {
		white-space: nowrap;
	}

	td {
		vertical-align: top;
		overflow-wrap: anywhere;
	}

	tr[data-parent-row] td:nth-child(4) {
		min-width: 10rem;
	}

	tr[data-parent-row] td:last-child {
		white-space: nowrap;
	}
`;

const CurrentValue = styled.div`
	display: grid;
	grid-template-columns: minmax(0, 1fr) auto;
	align-items: center;
	column-gap: var(--cds-spacing-03);

	> :last-child {
		margin-block: calc(-1 * var(--cds-spacing-02));
	}
`;

const ValuePreview = styled.span`
	display: block;
	width: 0;
	min-width: 100%;
	overflow: hidden;
	white-space: nowrap;
	text-overflow: ellipsis;
	font-family: var(--cds-code-01-font-family, 'IBM Plex Mono', monospace);
`;

const ValueCellPreview = styled(ValuePreview)`
	display: -webkit-box;
	-webkit-box-orient: vertical;
	-webkit-line-clamp: 3;
	line-clamp: 3;
	white-space: normal;
	overflow-wrap: anywhere;
`;

const ElementButton = styled.button<{$isIdentifier: boolean}>`
	all: unset;
	cursor: pointer;
	color: var(--cds-link-primary);
	overflow-wrap: ${({$isIdentifier}) => ($isIdentifier ? 'anywhere' : 'break-word')};

	&:hover {
		text-decoration: underline;
	}

	&:focus-visible {
		outline: 2px solid var(--cds-focus);
	}
`;

const IdentifierText = styled.span`
	overflow-wrap: anywhere;
`;

const TwoLines = styled.span`
	display: flex;
	flex-direction: column;
`;

const ActorLines = styled(TwoLines)`
	min-width: 3.5rem;
`;

const SecondaryLine = styled.span`
	${styles.helperText01};
	color: var(--cds-text-secondary);
`;

const InlineError = styled.div`
	display: flex;
	align-items: center;
	gap: var(--cds-spacing-03);
	padding: var(--cds-spacing-03) var(--cds-spacing-05);
	border-top: 1px solid var(--cds-border-subtle-01);

	.cds--inline-notification {
		flex: 1;
		max-width: none;
		margin: 0;
	}
`;

const Details = styled.div`
	position: sticky;
	inset-inline-start: var(--cds-spacing-05);
	max-width: calc(100cqw - var(--cds-spacing-05) - 4rem);
	display: flex;
	flex-direction: column;
	gap: var(--cds-spacing-05);
	white-space: normal;
`;

const DiffContainer = styled.div`
	display: flex;
	flex-direction: column;
	gap: var(--cds-spacing-02);
`;

const DiffColumns = styled.div`
	display: grid;
	grid-auto-flow: column;
	grid-auto-columns: minmax(0, 1fr);
	gap: var(--cds-spacing-05);
`;

const DiffColumnHeader = styled.div`
	display: flex;
	align-items: center;
	justify-content: space-between;
	gap: var(--cds-spacing-03);
	min-height: 2rem;
	color: var(--cds-text-secondary);
	${styles.label01};
`;

const FullDiffContent = styled.div`
	&:focus {
		outline: none;
	}
`;

const Meta = styled.dl`
	display: grid;
	grid-template-columns: repeat(auto-fit, minmax(10rem, 1fr));
	gap: var(--cds-spacing-04);
	${styles.bodyCompact01};

	dt {
		color: var(--cds-text-secondary);
		${styles.label01};
	}

	dd {
		overflow-wrap: anywhere;
	}
`;

const DetailsActions = styled.div`
	display: flex;
	gap: var(--cds-spacing-03);
	align-items: center;
`;

const MessageContainer = styled.div`
	display: flex;
	flex-direction: column;
	align-items: center;
	justify-content: center;
	gap: var(--cds-spacing-05);
	flex: 1;
	min-height: 0;
	padding: var(--cds-spacing-05);
	text-align: center;
`;

export {
	Container,
	Header,
	BackButton,
	HeadingRow,
	Title,
	InlineCode,
	Facts,
	Count,
	HeaderNote,
	GapHeading,
	FilterControls,
	FilterChip,
	ScrollContainer,
	CurrentValue,
	ValuePreview,
	ValueCellPreview,
	ElementButton,
	IdentifierText,
	TwoLines,
	ActorLines,
	SecondaryLine,
	InlineError,
	MessageContainer,
	Details,
	DiffContainer,
	DiffColumns,
	DiffColumnHeader,
	FullDiffContent,
	Meta,
	DetailsActions,
};
