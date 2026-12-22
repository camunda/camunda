/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {Badge, Tooltip, TooltipContent, TooltipTrigger} from '@camunda/design-system';
import {File} from '@camunda/design-system/icons';
import type {AgentInstanceDocumentContent} from '@camunda/camunda-api-zod-schemas/8.11';
import {cn} from '#/shared/cn';
import {toDocumentInfo} from '#/operate/shared/Documents/documentInfo';
import {toHumanReadableBytes} from '#/operate/shared/Documents/humanReadableBytes';
import {middleTruncate} from '#/operate/shared/Documents/middleTruncate';
import {DownloadDocumentButton} from '#/operate/shared/Documents/shadcn.components/DownloadDocumentButton';
import {PreviewDocumentButton} from '#/operate/shared/Documents/shadcn.components/PreviewDocumentButton';
import {TruncatedText} from '#/operate/shared/TruncatedText/shadcn.components/TruncatedText';
import {getDocumentDeliveryTag, type DocumentDeliveryTag} from '../documentDelivery';

const TAG_BY_DELIVERY: Record<DocumentDeliveryTag, {dotClassName: string; labelKey: string; tooltipKey: string}> = {
	CONTENT: {
		dotClassName: 'bg-[var(--info-foreground-subtle)]',
		labelKey: 'operate.processInstance.details.agent.documentDelivery.content',
		tooltipKey: 'operate.processInstance.details.agent.documentDelivery.contentTooltip',
	},
	REFERENCE: {
		dotClassName: 'border-[1.5px] border-[var(--neutral-foreground-subtle)]',
		labelKey: 'operate.processInstance.details.agent.documentDelivery.reference',
		tooltipKey: 'operate.processInstance.details.agent.documentDelivery.referenceTooltip',
	},
};

const DocumentChip: React.FC<{block: AgentInstanceDocumentContent}> = ({block}) => {
	const {t} = useTranslation();
	const document = toDocumentInfo(block.documentReference);
	const hasSize = typeof document.size === 'number';
	const tag = getDocumentDeliveryTag(block);

	return (
		<div
			role="group"
			aria-label={document.fileName}
			className="flex min-h-8 w-fit max-w-full items-center gap-2 rounded-full border border-border py-0.5 pr-1 pl-3"
		>
			<File className="size-4 shrink-0 text-neutral-foreground-subtle" aria-hidden="true" />
			<TruncatedText text={document.fileName} className="min-w-0 text-sm">
				{middleTruncate(document.fileName)}
			</TruncatedText>
			{hasSize && (
				<span className="shrink-0 text-xs text-neutral-foreground-subtle">{toHumanReadableBytes(document.size)}</span>
			)}
			{tag !== null && (
				<Tooltip>
					<TooltipTrigger asChild>
						<span
							role="img"
							aria-label={t(TAG_BY_DELIVERY[tag].labelKey)}
							tabIndex={0}
							className="flex size-4 shrink-0 items-center justify-center rounded-full focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
						>
							<span className={cn('size-2 rounded-full', TAG_BY_DELIVERY[tag].dotClassName)} aria-hidden="true" />
						</span>
					</TooltipTrigger>
					<TooltipContent side="top">
						<div className="font-medium">{t(TAG_BY_DELIVERY[tag].labelKey)}</div>
						<div>{t(TAG_BY_DELIVERY[tag].tooltipKey)}</div>
					</TooltipContent>
				</Tooltip>
			)}
			{document.isExpired && <Badge variant="danger">{t('operate.shared.documents.expired')}</Badge>}
			<PreviewDocumentButton document={document} labelSuffix={document.fileName} />
			<DownloadDocumentButton document={document} labelSuffix={document.fileName} />
		</div>
	);
};

export {DocumentChip};
