/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {View} from './BasePage';

class Notifications extends View {
	getByNotificationTitle(title: string) {
		return this.page.getByRole('status').filter({hasText: title});
	}

	getByToastTitle(title: string) {
		return this.page.locator('[data-sonner-toast]').filter({hasText: title});
	}

	getByActionableNotificationTitle(title: string) {
		return this.page.getByRole('alertdialog').filter({hasText: title});
	}

	getActionButton(title: string, label: string) {
		return this.getByActionableNotificationTitle(title).getByRole('button', {name: label});
	}
}

export {Notifications};
