/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {observer} from 'mobx-react-lite';
import {LogOut} from '@camunda/design-system/icons';
import {
	Avatar,
	Button,
	DropdownMenu,
	DropdownMenuContent,
	DropdownMenuItem,
	DropdownMenuLabel,
	DropdownMenuSeparator,
	DropdownMenuTrigger,
	Label,
	RadioGroup,
	RadioGroupItem,
	Text,
} from '@camunda/design-system';
import {languageItems} from '#/shared/i18n';
import {themeStore} from '#/shared/theme/theme';

const themeOptions = [
	['light', 'tasklist.headerThemeLight'],
	['system', 'tasklist.headerThemeSystem'],
	['dark', 'tasklist.headerThemeDark'],
] as const;

type Props = {
	displayName: string;
	email?: string | null;
	canLogout: boolean;
	onLogout: () => void;
	onOpenCookiePreferences?: () => void;
	onThemeChange?: (theme: (typeof themeOptions)[number][0]) => void;
};

const AccountMenu: React.FC<Props> = observer(
	({displayName, email, canLogout, onLogout, onOpenCookiePreferences, onThemeChange}) => {
		const {t, i18n} = useTranslation();
		const {selectedTheme, changeTheme} = themeStore;
		const selectedLanguage = i18n.language.split('-')[0];

		return (
			<DropdownMenu>
				<DropdownMenuTrigger asChild>
					<Button type="button" variant="ghost" size="icon" className="rounded-full">
						<Avatar name={displayName} size="sm" aria-hidden />
						<span className="sr-only">{t('headerSettingsLabel')}</span>
					</Button>
				</DropdownMenuTrigger>
				<DropdownMenuContent align="end" className="w-56">
					<DropdownMenuLabel className="flex flex-col gap-0.5 font-normal">
						<span>{displayName}</span>
						{email ? (
							<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle">
								{email}
							</Text>
						) : null}
					</DropdownMenuLabel>
					<DropdownMenuSeparator />
					<div className="px-2 py-1.5">
						<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle">
							{t('tasklist.headerThemeLabel')}
						</Text>
						<RadioGroup
							aria-label={t('tasklist.headerThemeLabel')}
							value={selectedTheme}
							onValueChange={(value) => {
								const theme = value as typeof selectedTheme;
								changeTheme(theme);
								onThemeChange?.(theme);
							}}
							className="mt-2 gap-2"
						>
							{themeOptions.map(([value, label]) => (
								<Label key={value} className="flex items-center gap-2">
									<RadioGroupItem value={value} />
									{t(label)}
								</Label>
							))}
						</RadioGroup>
					</div>

					<DropdownMenuSeparator />
					<div className="px-2 py-1.5">
						<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle">
							{t('languageSelectorTitle')}
						</Text>
						<RadioGroup
							aria-label={t('languageSelectorTitle')}
							value={selectedLanguage}
							onValueChange={(value) => {
								i18n.changeLanguage(value);
								localStorage.setItem('language', value);
							}}
							className="mt-2 gap-2"
						>
							{languageItems.map(({id, label}) => (
								<Label key={id} className="flex items-center gap-2">
									<RadioGroupItem value={id} />
									{label}
								</Label>
							))}
						</RadioGroup>
					</div>

					<DropdownMenuSeparator />
					{onOpenCookiePreferences === undefined ? null : (
						<DropdownMenuItem onClick={onOpenCookiePreferences}>{t('headerCookiePreferencesLabel')}</DropdownMenuItem>
					)}
					<DropdownMenuItem asChild>
						<a
							href="https://camunda.com/legal/terms/camunda-platform/camunda-platform-8-saas-trial/"
							target="_blank"
							rel="noopener noreferrer"
						>
							{t('headerTermsOfUseLabel')}
						</a>
					</DropdownMenuItem>
					<DropdownMenuItem asChild>
						<a href="https://camunda.com/legal/privacy/" target="_blank" rel="noopener noreferrer">
							{t('headerPrivacyPolicyLabel')}
						</a>
					</DropdownMenuItem>
					<DropdownMenuItem asChild>
						<a href="https://camunda.com/legal/imprint/" target="_blank" rel="noopener noreferrer">
							{t('headerImprintLabel')}
						</a>
					</DropdownMenuItem>

					{canLogout ? (
						<>
							<DropdownMenuSeparator />
							<DropdownMenuItem onClick={onLogout}>
								<LogOut aria-hidden />
								{t('headerLogOutLabel')}
							</DropdownMenuItem>
						</>
					) : null}

					<DropdownMenuSeparator />
					<Text as="div" variant="label-sm" className="px-2 py-1.5 text-neutral-foreground-subtle">
						{import.meta.env.VITE_VERSION ? (
							<div>{t('headerVersionLabel', {version: import.meta.env.VITE_VERSION})}</div>
						) : null}
						<div>{`© Camunda Services GmbH ${new Date().getFullYear()}. All rights reserved.`}</div>
					</Text>
				</DropdownMenuContent>
			</DropdownMenu>
		);
	},
);

export {AccountMenu};
