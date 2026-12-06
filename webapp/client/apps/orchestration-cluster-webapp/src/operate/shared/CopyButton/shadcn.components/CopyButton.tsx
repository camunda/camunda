/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Button, IconButton} from '@camunda/design-system';
import {Check, Copy} from '@camunda/design-system/icons';
import {useCallback, useEffect, useRef, useState} from 'react';
import {useTranslation} from 'react-i18next';

type TooltipSide = React.ComponentProps<typeof IconButton>['tooltipSide'];

type Props = {
	value: string;
	transformValue?: (value: string) => string;
	hasIconOnly?: boolean;
	tooltipAlignment?: string;
};

const COPY_FEEDBACK_TIMEOUT_MS = 5000;

function getTooltipSide(tooltipAlignment?: string): TooltipSide {
	if (tooltipAlignment?.includes('top')) {
		return 'top';
	}

	if (tooltipAlignment?.includes('bottom')) {
		return 'bottom';
	}

	if (tooltipAlignment?.includes('left')) {
		return 'left';
	}

	if (tooltipAlignment?.includes('right')) {
		return 'right';
	}

	return undefined;
}

const CopyButton: React.FC<Props> = ({value, transformValue, hasIconOnly, tooltipAlignment}) => {
	const {t} = useTranslation();
	const [copiedValue, setCopiedValue] = useState<string | null>(null);
	const [previousValue, setPreviousValue] = useState(value);
	const [hasError, setHasError] = useState(false);
	const copyTimeoutRef = useRef<ReturnType<typeof setTimeout> | null>(null);
	const copyGenerationRef = useRef(0);

	function resetTimeout() {
		if (copyTimeoutRef.current !== null) {
			clearTimeout(copyTimeoutRef.current);
			copyTimeoutRef.current = null;
		}
	}

	// Reset any copied or error state left over from a previous value whenever `value` changes.
	if (value !== previousValue) {
		setPreviousValue(value);
		setCopiedValue(null);
		setHasError(false);
	}

	const isCopied = copiedValue !== null && copiedValue === value;

	// Invalidate any in-flight copy whenever `value` changes.
	useEffect(() => {
		copyGenerationRef.current += 1;
	}, [value]);

	useEffect(() => {
		return () => {
			copyGenerationRef.current += 1;
			resetTimeout();
		};
	}, []);

	const fallbackCopyTextToClipboard = (text: string) => {
		const textArea = document.createElement('textarea');
		textArea.value = text;
		
		// Avoid scrolling to bottom
		textArea.style.top = '0';
		textArea.style.left = '0';
		textArea.style.position = 'fixed';

		document.body.appendChild(textArea);
		textArea.focus();
		textArea.select();

		try {
			const successful = document.execCommand('copy');
			if (!successful) {
				throw new Error('Fallback copy failed');
			}
		} finally {
			document.body.removeChild(textArea);
		}
	};

	const handleCopy = useCallback(() => {
		const sourceValue = value;
		const copiedText = transformValue?.(sourceValue) ?? sourceValue;
		const copyGeneration = copyGenerationRef.current;

		const onSuccess = () => {
			if (copyGenerationRef.current !== copyGeneration) return;
			setCopiedValue(sourceValue);
			setHasError(false);
			resetTimeout();
			copyTimeoutRef.current = setTimeout(() => {
				setCopiedValue(null);
			}, COPY_FEEDBACK_TIMEOUT_MS);
		};

		const onError = () => {
			if (copyGenerationRef.current !== copyGeneration) return;
			setHasError(true);
			resetTimeout();
			copyTimeoutRef.current = setTimeout(() => {
				setHasError(false);
			}, COPY_FEEDBACK_TIMEOUT_MS);
		};

		if (navigator.clipboard && navigator.clipboard.writeText) {
			navigator.clipboard.writeText(copiedText).then(onSuccess).catch(() => {
				try {
					fallbackCopyTextToClipboard(copiedText);
					onSuccess();
				} catch {
					onError();
				}
			});
		} else {
			try {
				fallbackCopyTextToClipboard(copiedText);
				onSuccess();
			} catch {
				onError();
			}
		}
	}, [transformValue, value]);

	const label = hasError 
		? t('operate.shared.copyButton.copyFailed') 
		: isCopied 
			? t('operate.shared.copyButton.copied') 
			: t('operate.shared.copyButton.copy');

	const tooltipLabel = hasError
		? t('operate.shared.copyButton.copyFailed')
		: isCopied
			? t('operate.shared.copyButton.copiedToClipboard')
			: t('operate.shared.copyButton.copyToClipboard');
			
	const Icon = isCopied ? Check : Copy;

	const liveAnnouncement = (
		<span className="sr-only" role="status" aria-live="polite">
			{hasError ? tooltipLabel : isCopied ? tooltipLabel : ''}
		</span>
	);

	if (hasIconOnly) {
		return (
			<>
				<IconButton
					variant="ghost"
					size="sm"
					label={tooltipLabel}
					icon={Icon}
					tooltipSide={getTooltipSide(tooltipAlignment)}
					onClick={handleCopy}
				/>
				{liveAnnouncement}
			</>
		);
	}

	return (
		<>
			<Button variant="ghost" size="sm" onClick={handleCopy}>
				<Icon className="size-4" aria-hidden="true" />
				{label}
			</Button>
			{liveAnnouncement}
		</>
	);
};

export {CopyButton};
