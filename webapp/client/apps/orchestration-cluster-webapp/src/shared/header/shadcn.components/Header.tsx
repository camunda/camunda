/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {AppHeader, AppSidebar, CamundaLogo, SidebarProvider} from '@camunda/design-system';
import {SaasNotifications} from '@camunda/oc-saas-notifications';
import {useC3Profile} from '@camunda/camunda-composite-components';
import {useSuspenseQuery} from '@tanstack/react-query';
import {Link} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {authenticationStore} from '#/shared/auth/authentication.store';
import {C3Provider, type CurrentApp} from '#/shared/c3/components/C3Provider';
import {getBootConfig} from '#/shared/config/getBootConfig';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {queries} from '#/shared/http/queries';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {useSidebarNavigation} from '#/shared/header/useSidebarNavigation.shadcn';
import {AccountMenu} from './AccountMenu';
import {Breadcrumbs} from './Breadcrumbs';
import {HeaderBadges} from './HeaderBadges';
import {HelpMenu} from './HelpMenu';
import {useCallback, useMemo} from 'react';

const SKIP_TO_CONTENT_TARGET_ID = 'main-content';
const SIDEBAR_COLLAPSED_WIDTH = '3.5rem';
const SIDEBAR_EXPANDED_WIDTH = '12.25rem';

type Props = {
	children: React.ReactNode;
	currentApp: CurrentApp | undefined;
	initialSaasToken: string | null;
};

const SaasAccountMenu: React.FC<React.ComponentProps<typeof AccountMenu>> = (props) => {
	const {onThemeChange} = useC3Profile();

	return <AccountMenu {...props} onThemeChange={onThemeChange} />;
};

const Header: React.FC<Props> = ({children, currentApp, initialSaasToken}) => {
	const {t, i18n} = useTranslation();
	const {data: currentUser} = useSuspenseQuery(queries.getCurrentUser());
	const {ariaLabel, homeRoute, items} = useSidebarNavigation(currentUser);
	const {canLogout} = getClientConfig().authentication;
	const {organizationId, clusterId} = getBootConfig();
	const isSaas = organizationId !== null && clusterId !== null;
	const breadcrumb =
		currentApp === undefined ? undefined : <Breadcrumbs currentApp={currentApp} webappLinks={currentUser.c8Links} />;
	const globalActions = useMemo(
		() =>
			isSaas && initialSaasToken !== null
				? [
						{
							key: 'notifications',
							label: t('headerNotificationsLabel'),
							element: (
								<SaasNotifications
									locale={i18n.resolvedLanguage}
									labels={{
										title: t('headerNotificationsLabel'),
										loading: t('headerNotificationsLoading'),
										empty: t('headerNotificationsEmptyDescription'),
									}}
								/>
							),
						},
					]
				: undefined,
		[i18n.resolvedLanguage, initialSaasToken, isSaas, t],
	);

	const handleLogout = useCallback(() => {
		notificationsStore.displayNotification({
			kind: 'info',
			title: t('notificationLogOutTitle'),
			subtitle: t('notificationLogOutSubtitle'),
			isDismissable: true,
		});
		setTimeout(authenticationStore.handleLogout, 1000);
	}, [t]);
	const handleSkipToContent = useCallback((event: React.MouseEvent<HTMLElement>) => {
		if (event.target instanceof Element && event.target.closest(`a[href="#${SKIP_TO_CONTENT_TARGET_ID}"]`) !== null) {
			event.preventDefault();
			document.getElementById(SKIP_TO_CONTENT_TARGET_ID)?.focus();
		}
	}, []);
	const handleCookiePreferences = useMemo(
		() =>
			window.Osano?.cm !== undefined
				? () => {
						window.Osano?.cm?.showDrawer('osano-cm-dom-info-dialog-open');
					}
				: undefined,
		[],
	);

	return (
		<C3Provider currentApp={currentApp} initialSaasToken={initialSaasToken}>
			<SidebarProvider
				defaultExpanded={false}
				defaultWidth={SIDEBAR_EXPANDED_WIDTH}
				collapsedWidth={SIDEBAR_COLLAPSED_WIDTH}
			>
				<div className="h-dvh overflow-hidden bg-background text-neutral-foreground-strong">
					<AppHeader
						skipToContentTargetId={SKIP_TO_CONTENT_TARGET_ID}
						onClick={handleSkipToContent}
						logo={
							<Link aria-label={t('loginLogoLabel')} className="flex items-center" to={homeRoute}>
								<CamundaLogo />
							</Link>
						}
						breadcrumb={breadcrumb}
						trailing={<HeaderBadges />}
						globalActions={globalActions}
						actions={
							<>
								<HelpMenu isPaidPlan={['paid-cc', 'enterprise'].includes(currentUser.salesPlanType ?? '')} />
								{isSaas && initialSaasToken !== null ? (
									<SaasAccountMenu
										displayName={currentUser.displayName ?? currentUser.username}
										email={currentUser.email}
										canLogout={canLogout}
										onLogout={handleLogout}
										onOpenCookiePreferences={handleCookiePreferences}
									/>
								) : (
									<AccountMenu
										displayName={currentUser.displayName ?? currentUser.username}
										email={currentUser.email}
										canLogout={canLogout}
										onLogout={handleLogout}
										onOpenCookiePreferences={handleCookiePreferences}
									/>
								)}
							</>
						}
					/>
					<AppSidebar
						ariaLabel={ariaLabel}
						items={items}
						linkComponent={Link}
						resizable={false}
						expandedWidth={SIDEBAR_EXPANDED_WIDTH}
						collapsedWidth={SIDEBAR_COLLAPSED_WIDTH}
					/>
					<div className="flex h-[calc(100dvh-3rem)]">
						<div className="w-(--app-sidebar-width) shrink-0 transition-[width] duration-150 ease-out" />
						<div className="min-w-0 flex-1 overflow-auto">{children}</div>
					</div>
				</div>
			</SidebarProvider>
		</C3Provider>
	);
};

export {Header};
