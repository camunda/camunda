/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import styled from 'styled-components';
import {styles} from '@carbon/type';

const Container = styled.section`
	height: 100%;
	display: flex;
	flex-direction: column;
	min-height: 0;
`;

const Header = styled.header`
	display: flex;
	flex-direction: column;
	gap: var(--cds-spacing-03);
	padding: 0 var(--cds-spacing-05) var(--cds-spacing-04);
	border-bottom: 1px solid var(--cds-border-subtle-01);
`;

const BackButtonContainer = styled.div`
	margin-left: calc(-1 * var(--cds-spacing-05));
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

const Facts = styled.dl`
	display: grid;
	grid-template-columns: max-content minmax(0, 1fr);
	column-gap: var(--cds-spacing-05);
	row-gap: var(--cds-spacing-02);
	${styles.bodyCompact01};

	dt {
		color: var(--cds-text-secondary);
	}

	dd {
		min-width: 0;
	}
`;

const Count = styled.p`
	${styles.helperText01};
	color: var(--cds-text-secondary);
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
		overflow-x: inherit;
	}

	th {
		white-space: nowrap;
	}

	td[data-column-key='value'] {
		min-width: 10rem;
	}

	td[data-column-key='element'],
	td[data-column-key='actor'],
	td[data-column-key='operation'] {
		overflow-wrap: break-word;
	}

	td[data-column-key='time'] {
		white-space: nowrap;
	}

	@container (max-width: 32rem) {
		.cds--data-table th,
		.cds--data-table td,
		.cds--data-table .cds--table-sort {
			padding-inline: var(--cds-spacing-03);
		}

		.cds--data-table th .cds--table-header-label {
			padding-inline: 0;
		}

		td[data-column-key='value'] {
			min-width: 8rem;
		}
	}

	@container (max-width: 28rem) {
		.cds--data-table th,
		.cds--data-table td,
		.cds--data-table .cds--table-sort {
			padding-inline: var(--cds-spacing-02);
		}

		td[data-column-key='value'] {
			min-width: 3rem;
		}
	}
`;

const GapMarker = styled.div`
	position: sticky;
	inset-inline-start: 0;
	padding: var(--cds-spacing-03) var(--cds-spacing-05);
	max-width: 100cqw;

	.cds--inline-notification {
		max-width: none;
		margin: 0;
	}
`;

const ValuePreview = styled.span<{$isUnavailable?: boolean}>`
	display: block;
	width: 0;
	min-width: 100%;
	overflow: hidden;
	white-space: nowrap;
	text-overflow: ellipsis;
	font-family: ${({$isUnavailable}) => ($isUnavailable ? 'inherit' : "var(--cds-code-01-font-family, 'IBM Plex Mono', monospace)")};
	font-style: ${({$isUnavailable}) => ($isUnavailable ? 'italic' : 'normal')};
	color: ${({$isUnavailable}) => ($isUnavailable ? 'var(--cds-text-secondary)' : 'inherit')};
`;

const ValueCellPreview = styled(ValuePreview)`
	display: -webkit-box;
	-webkit-box-orient: vertical;
	-webkit-line-clamp: 3;
	line-clamp: 3;
	white-space: normal;
	overflow-wrap: anywhere;
`;

const StepButton = styled.button<{$isIdentifier: boolean}>`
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

const SecondaryLine = styled.span`
	${styles.helperText01};
	color: var(--cds-text-secondary);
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
	grid-template-columns: repeat(2, minmax(0, 1fr));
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

const Placeholder = styled.span`
	font-style: italic;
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
	height: 100%;
	padding: var(--cds-spacing-05);
	text-align: center;
`;

export {
	Container,
	Header,
	BackButtonContainer,
	Title,
	Facts,
	Count,
	FilterControls,
	FilterChip,
	ScrollContainer,
	GapMarker,
	ValuePreview,
	ValueCellPreview,
	StepButton,
	IdentifierText,
	TwoLines,
	SecondaryLine,
	Details,
	DiffContainer,
	DiffColumns,
	DiffColumnHeader,
	Placeholder,
	FullDiffContent,
	Meta,
	DetailsActions,
	MessageContainer,
};
