/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Badge, Popover, PopoverContent, PopoverTrigger, Text} from '@camunda/design-system';
import type {License} from '@camunda/camunda-api-zod-schemas/8.11';
import type {TFunction} from 'i18next';
import {Trans, useTranslation} from 'react-i18next';
import {useMemo} from 'react';

const DAY_MS = 1000 * 60 * 60 * 24;
const EXPIRY_WARNING_THRESHOLD_MS = DAY_MS * 30;
const NON_PRODUCTION_TERMS_LINK = 'https://legal.camunda.com/#self-managed-non-production-terms';
const SALES_CONTACT_LINK = 'https://camunda.com/contact/';

type Variant = {
	key: string;
	label: string;
	tone: 'neutral' | 'warning' | 'danger';
	details?: React.ReactNode;
};

const externalLink = (href: string) => (
	<a href={href} target="_blank" rel="noopener noreferrer" className="underline" />
);

function getVariants(license: License, t: TFunction): Variant[] {
	const variants: Variant[] = [
		{
			key: 'license-status',
			label: license.validLicense ? t('tasklist.headerProductionLicenseLabel') : t('headerNonProductionLicenseLabel'),
			tone: 'neutral',
			details: license.validLicense ? undefined : (
				<Trans
					i18nKey="headerNonProductionLicenseText"
					components={{2: externalLink(NON_PRODUCTION_TERMS_LINK), 6: externalLink(SALES_CONTACT_LINK)}}
				/>
			),
		},
	];

	if (!license.isCommercial) {
		const expiresAt = license.expiresAt === null ? undefined : Date.parse(license.expiresAt);
		const now = Date.now();

		if (expiresAt !== undefined && expiresAt < now) {
			variants.push({
				key: 'non-commercial-expired',
				label: t('tasklist.headerNonCommercialLicenseExpiredLabel'),
				tone: 'danger',
				details: t('tasklist.headerNonCommercialLicenseExpiredTitle'),
			});
		} else if (expiresAt !== undefined && expiresAt - EXPIRY_WARNING_THRESHOLD_MS < now) {
			const daysLeft = Math.max(0, Math.floor((expiresAt - now) / DAY_MS));
			variants.push({
				key: 'non-commercial-expiring',
				label: t('tasklist.headerNonCommercialLicenseExpiringLabel', {count: daysLeft}),
				tone: 'warning',
				details: t('tasklist.headerNonCommercialLicenseExpiringTitle'),
			});
		} else {
			variants.push({
				key: 'non-commercial',
				label: t('tasklist.headerNonCommercialLicenseLabel'),
				tone: 'neutral',
			});
		}
	}

	return variants;
}

type Props = {
	license: License;
};

const LicenseBadges: React.FC<Props> = ({license}) => {
	const {t} = useTranslation();
	const variants = useMemo(() => getVariants(license, t), [license, t]);

	if (license.licenseType === 'saas') {
		return null;
	}

	return (
		<div className="flex items-center gap-2">
			{variants.map(({key, label, tone, details}) =>
				details === undefined ? (
					<Badge key={key} variant={tone}>
						{label}
					</Badge>
				) : (
					<Popover key={key}>
						<PopoverTrigger asChild>
							<Badge asChild variant={tone}>
								<button type="button" className="cursor-pointer">
									{label}
								</button>
							</Badge>
						</PopoverTrigger>
						<PopoverContent align="end" className="w-72">
							<Text as="p" variant="body-sm">
								{details}
							</Text>
						</PopoverContent>
					</Popover>
				),
			)}
		</div>
	);
};

export {LicenseBadges};
