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

const ScrollContainer = styled.div`
	position: relative;
	flex: 1 0 0;
	min-height: 0;
	overflow: auto;
	background-color: var(--cds-layer);

	th {
		white-space: nowrap;
	}

	td {
		vertical-align: top;
		overflow-wrap: anywhere;
	}

	td:nth-child(5) {
		min-width: 10rem;
	}

	td:last-child {
		white-space: nowrap;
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

const TwoLines = styled.span`
	display: flex;
	flex-direction: column;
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
	BackButtonContainer,
	Title,
	Facts,
	Count,
	ScrollContainer,
	ValuePreview,
	ValueCellPreview,
	TwoLines,
	SecondaryLine,
	InlineError,
	MessageContainer,
};
