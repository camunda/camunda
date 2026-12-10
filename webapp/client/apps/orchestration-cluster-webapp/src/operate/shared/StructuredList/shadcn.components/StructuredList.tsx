/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import React, {useRef} from 'react';
import {Table, TableBody, TableCell, TableHead, TableHeader, TableRow} from '@camunda/design-system';
import {InfiniteScroller} from '#/operate/shared/InfiniteScroller/InfiniteScroller';
import {cn} from '#/shared/cn';

type Column = {
	cellContent: React.ReactNode;
	width?: string;
	className?: string;
};

type RowProps = {
	columns: Column[];
	dataTestId?: string;
	key: string;
};

type Props = {
	label: string;
	headerSize?: 'sm' | 'md';
	minWidth?: string;
	headerColumns: Column[];
	rows: RowProps[];
	className?: string;
	/**
	 * Extra row(s) rendered directly inside the `<tbody>`, ahead of `rows`. Typed as `<tr>`
	 * element(s) rather than `React.ReactNode` (unlike the Carbon counterpart, which wraps its
	 * body in a non-table `StructuredListBody` and tolerates arbitrary content): this component
	 * renders a real `<table>`, where only `<tr>` is valid markup directly under `<tbody>`.
	 */
	dynamicRows?: React.ReactElement<React.ComponentProps<'tr'>> | React.ReactElement<React.ComponentProps<'tr'>>[];
	verticalCellPadding?: string;
	dataTestId?: string;
	cellClassName?: string;
	containerClassName?: string;
	headerClassName?: string;
} & Pick<React.ComponentProps<typeof InfiniteScroller>, 'onVerticalScrollStartReach' | 'onVerticalScrollEndReach'>;

const StructuredRows: React.FC<Pick<Props, 'rows' | 'verticalCellPadding' | 'cellClassName'>> = ({
	rows,
	verticalCellPadding,
	cellClassName = 'align-top',
}) => {
	return (
		<>
			{rows.map(({key, dataTestId, columns}) => (
				<TableRow key={key} data-testid={dataTestId}>
					{columns.map(({cellContent, width, className}, index) => (
						<TableCell
							key={index}
							className={cn(cellClassName, className)}
							style={{
								width,
								...(verticalCellPadding ? {paddingTop: verticalCellPadding, paddingBottom: verticalCellPadding} : {}),
							}}
							onFocus={(event) => {
								event.stopPropagation();
							}}
						>
							{cellContent}
						</TableCell>
					))}
				</TableRow>
			))}
		</>
	);
};

const StructuredList: React.FC<Props> = ({
	label,
	headerSize = 'md',
	minWidth,
	headerColumns,
	rows,
	className,
	dynamicRows,
	verticalCellPadding,
	dataTestId,
	onVerticalScrollStartReach,
	onVerticalScrollEndReach,
	cellClassName,
	containerClassName,
	headerClassName,
}) => {
	const scrollableContentRef = useRef<HTMLDivElement | null>(null);

	return (
		<div
			className={cn(
				'overflow-y-auto',
				minWidth && '[&_table]:min-w-(--structured-list-min-width) [&_table]:table-fixed',
				className,
			)}
			style={minWidth ? ({'--structured-list-min-width': minWidth} as React.CSSProperties) : undefined}
			data-testid={dataTestId}
			ref={scrollableContentRef}
		>
			<Table aria-label={label} containerClassName={containerClassName}>
				<TableHeader className={headerClassName}>
					<TableRow>
						{headerColumns.map(({cellContent, width}, index) => (
							<TableHead key={index} className={cn(headerSize === 'sm' && 'text-xs')} style={{width}}>
								{cellContent}
							</TableHead>
						))}
					</TableRow>
				</TableHeader>
				<InfiniteScroller
					onVerticalScrollStartReach={onVerticalScrollStartReach}
					onVerticalScrollEndReach={onVerticalScrollEndReach}
					scrollableContainerRef={scrollableContentRef}
				>
					<TableBody className="[&_tr:last-child]:border-0">
						{dynamicRows}
						<StructuredRows rows={rows} verticalCellPadding={verticalCellPadding} cellClassName={cellClassName} />
					</TableBody>
				</InfiniteScroller>
			</Table>
		</div>
	);
};

export {StructuredList, StructuredRows};
