/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState, type ReactNode} from 'react';
import {Spinner, Tooltip, TooltipContent, TooltipTrigger} from '@camunda/design-system';
import {Copy} from '@camunda/design-system/icons';
import {useTranslation} from 'react-i18next';
import {cn} from '#/shared/cn';
import {FONT_SIZE_PX, LINE_HEIGHT_PX} from '../editorMetrics';
import {BORDER_WIDTH_PX, INVALID_RING, VERTICAL_PADDING_PX} from './editorStyles';
import {notificationsStore} from '#/shared/notifications/notifications.store';

type Props = {
	value: string;
	placeholder: string;
	label: string;
	height: number;
	isInvalid: boolean;
	renderButton?: () => ReactNode;
	onCopy?: () => Promise<string>;
};

const ReadOnlyEditor = ({value, placeholder, label, height, isInvalid, renderButton, onCopy}: Props) => {
	const {t} = useTranslation();
	const displayedValue = value || placeholder;
	const [isCopying, setIsCopying] = useState(false);
	const notify = (kind: 'success' | 'error', title: string) =>
		notificationsStore.displayNotification({kind, title, isDismissable: true});

	const handleCopy = async () => {
		if (isCopying) {
			return;
		}
		setIsCopying(true);
		try {
			let valueToCopy = value;
			if (onCopy) {
				try {
					valueToCopy = await onCopy();
				} catch {
					notify('error', t('operate.shared.editors.fetchFailed', {label}));
					return;
				}
			}
			try {
				await navigator.clipboard.writeText(valueToCopy);
				notify('success', t('operate.shared.editors.copied', {label}));
			} catch {
				notify('error', t('operate.shared.editors.copyFailed', {label}));
			}
		} finally {
			setIsCopying(false);
		}
	};

	return (
		<div
			className={cn(
				'group -mx-px min-h-8 rounded-lg border border-transparent',
				value === '' && 'text-neutral-foreground-subtle',
				isInvalid && INVALID_RING,
			)}
		>
			<div className="grid">
				<Tooltip>
					<TooltipTrigger asChild>
						<div>
							<pre
								style={{
									maxHeight: height,
									paddingBlock: VERTICAL_PADDING_PX - BORDER_WIDTH_PX,
									fontSize: FONT_SIZE_PX,
									lineHeight: `${LINE_HEIGHT_PX}px`,
								}}
								tabIndex={0}
								role="button"
								aria-label={t('operate.shared.editors.copyValue', {label, value: displayedValue})}
								aria-disabled={isCopying}
								onClick={handleCopy}
								onKeyDown={(event) => {
									if (event.key === 'Enter' || event.key === ' ') {
										event.preventDefault();
										void handleCopy();
									}
								}}
								className="m-0 cursor-pointer overflow-y-auto pr-7 font-mono wrap-anywhere whitespace-pre-wrap [tab-size:2] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring"
							>
								{displayedValue}
							</pre>
						</div>
					</TooltipTrigger>
					<TooltipContent side="top" align="end">
						{t('operate.shared.copyButton.copyToClipboard')}
					</TooltipContent>
				</Tooltip>
				<div
					style={{height: LINE_HEIGHT_PX, marginBlock: VERTICAL_PADDING_PX - BORDER_WIDTH_PX}}
					className="pointer-events-none col-start-1 row-start-1 flex items-center justify-end pr-2"
				>
					{isCopying ? (
						<Spinner size="default" accessibleLabel={t('operate.shared.editors.copying')} />
					) : (
						<Copy aria-hidden className="size-4 opacity-[0] group-focus-within:opacity-100 group-hover:opacity-100" />
					)}
				</div>
			</div>
			{renderButton?.()}
		</div>
	);
};

export {ReadOnlyEditor};
