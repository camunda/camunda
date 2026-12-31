/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';
import {waitForAssertion} from 'utils/waitForAssertion';
import {sleep} from 'utils/sleep';

// Older images append "(suspended)" via aria-label; newer ones name the link
// after its content, which includes the suspended icon's description.
const SUSPENDED_TASK_NAME = /\(suspended\)$|Process instance suspended\./;

export type TaskCard = {
  readonly name: string;
  readonly assignee?: string;
};

class TaskPanelPage {
  readonly availableTasks: Locator;
  readonly taskCards: Locator;
  // The element that actually scrolls the virtualized list -- scrolling the
  // page itself does nothing here, and neither does scrolling the tasks
  // side panel that wraps it.
  readonly scrollableList: Locator;
  readonly filterSelectButton: Locator;
  private page: Page;
  readonly taskListPageBanner: Locator;
  readonly completedHeading: Locator;
  readonly autoSelectSwitch: Locator;

  constructor(page: Page) {
    this.page = page;
    this.availableTasks = page.getByRole('region', {
      name: 'Tasks side panel',
    });
    this.taskCards = this.availableTasks.locator('article');
    this.scrollableList = this.availableTasks.getByTestId('scrollable-list');
    // "Filters" on older images, "Filters: <selected filter>" on newer ones;
    // this suite runs against the published image, which can lag behind.
    this.filterSelectButton = page.getByRole('button', {
      name: /^Filters(:|$)/,
    });
    this.taskListPageBanner = page.getByRole('link', {
      name: 'Camunda logo',
    });
    this.completedHeading = this.filterSelectButton.getByText('Completed', {
      exact: true,
    });
    this.autoSelectSwitch = page.getByRole('switch', {
      name: 'Auto-select first available task',
    });
  }

  async openTask(name: string, options: {timeout?: number} = {}) {
    const timeout = options.timeout ?? 10000;
    const task = this.taskCardByName(name);

    await waitForAssertion({
      assertion: async () => {
        await this.scrollListToTop();
        await this.walkListFor(task, timeout);
        await task.getByRole('link').click({timeout});
        await expect(this.page).toHaveURL(/\/tasklist\/[^/?]+/);
      },
      onFailure: async () => {
        await this.reloadPage();
      },
    });
  }

  async openTaskByKey(userTaskKey: string, options: {timeout?: number} = {}) {
    const timeout = options.timeout ?? 10000;
    const link = this.taskLinkByKey(userTaskKey);

    await waitForAssertion({
      assertion: async () => {
        await this.scrollListToTop();
        await this.walkListFor(link, timeout);
        await link.click({timeout});
        await expect(this.page).toHaveURL(
          new RegExp(`/tasklist/${userTaskKey}(?:[/?]|$)`),
        );
      },
      onFailure: async () => {
        await this.reloadPage();
      },
    });
  }

  async assertTaskCardVisible(
    name: string,
    options: {timeout?: number} = {},
  ): Promise<void> {
    const card = this.taskCardByName(name);
    await this.waitForTaskCard(card, name, options.timeout ?? 10000);
  }

  taskCardByName(text: string): Locator {
    return this.taskCards
      .filter({has: this.page.getByText(text, {exact: true})})
      .first();
  }

  taskLinkByKey(userTaskKey: string): Locator {
    return this.availableTasks.locator(`a[href*="/tasklist/${userTaskKey}"]`);
  }

  taskLinkByName(name: string): Locator {
    return this.taskCardByName(name).getByRole('link');
  }

  async assertTaskSuspended(
    name: string,
    suspended = true,
    options: {timeout?: number} = {},
  ): Promise<void> {
    await this.scrollListToTop();
    await this.walkListFor(
      this.taskCardByName(name),
      options.timeout ?? 15_000,
    );
    const link = this.taskLinkByName(name);
    await expect(link).toBeVisible({timeout: 15_000});
    if (suspended) {
      await expect(link).toHaveAccessibleName(SUSPENDED_TASK_NAME, {
        timeout: 15_000,
      });
    } else {
      await expect(link).not.toHaveAccessibleName(SUSPENDED_TASK_NAME, {
        timeout: 15_000,
      });
    }
  }

  private async waitForTaskCard(
    task: Locator,
    name: string,
    timeout: number,
  ): Promise<void> {
    await waitForAssertion({
      assertion: async () => {
        await this.scrollListToTop();
        await this.walkListFor(task, timeout);
        await expect(task).toBeVisible({timeout: 5000});
      },
      onFailure: async () => {
        // Nothing in the list matched: force a fresh fetch in case the route's
        // 5s poll is not keeping up under CI load.
        console.log(
          `Task "${name}" not visible yet, reloading and retrying...`,
        );
        await this.reloadPage();
      },
    });
  }

  /**
   * Scrolls the virtualized task list until `task` is rendered or `timeout`
   * runs out. Each round scrolls only as far as the last rendered card, so the
   * list is never scrolled past cards that have not been fetched yet; once the
   * end of the list is reached the walk restarts from the top.
   */
  private async walkListFor(task: Locator, timeout: number): Promise<void> {
    const deadline = Date.now() + timeout;
    let idleRounds = 0;

    while (Date.now() < deadline) {
      if ((await task.count()) > 0) {
        return;
      }
      if ((await this.taskCards.count()) === 0) {
        // List is still loading, or there are no tasks at all.
        await sleep(500);
        continue;
      }

      const offsetBefore = await this.listScrollOffset();
      await this.taskCards
        .last()
        .scrollIntoViewIfNeeded()
        .catch(() => {});

      if ((await this.listScrollOffset()) > offsetBefore) {
        idleRounds = 0;
        continue;
      }

      // The list did not move: either the next page is still being fetched or
      // this is the end of the list. Wait for the fetch, and after a few idle
      // rounds treat it as the end and walk the list again from the top, where
      // anything indexed in the meantime will have landed.
      idleRounds++;
      if (idleRounds > 3) {
        await this.scrollListToTop();
        idleRounds = 0;
      }
      await sleep(500);
    }
  }

  private async scrollListToTop(): Promise<void> {
    await this.scrollableList
      .evaluate((list) => {
        list.scrollTop = 0;
      })
      .catch(() => {});
  }

  private async listScrollOffset(): Promise<number> {
    return await this.scrollableList
      .evaluate((list) => list.scrollTop)
      .catch(() => 0);
  }

  async filterBy(
    option:
      | 'All open tasks'
      | 'Unassigned'
      | 'Assigned to me'
      | 'Completed'
      | 'Custom',
  ) {
    let retryCount = 0;
    const maxRetries = 5;
    while (retryCount < maxRetries) {
      try {
        await expect(this.filterSelectButton).toBeVisible({timeout: 10000});
        await this.filterSelectButton.click();

        const menuItem = this.page.getByRole('menuitem', {
          name: option,
          exact: true,
        });
        await expect(menuItem).toBeVisible({timeout: 10000});
        await menuItem.click();

        // Selecting an item closes the dropdown menu on its own.
        await expect(menuItem).toBeHidden({timeout: 10000});

        if (option === 'All open tasks') {
          // "All open tasks" is the default filter, so the router omits it
          // from the URL — this tab lands on /tasklist with no `filter=`
          // param and there is no `all-open` segment to wait for.
          await expect(this.page).toHaveURL(
            /\/tasklist\/?(?:\?(?!.*\bfilter=).*)?$/,
            {timeout: 15000},
          );
        } else {
          const expectedSegment =
            option === 'Assigned to me'
              ? 'assigned-to-me'
              : option.toLowerCase().replace(/\s+/g, '-');

          const filterRegex = new RegExp(`filter=${expectedSegment}(?:&|$)`);
          await expect(this.page).toHaveURL(filterRegex, {timeout: 15000});
        }
        return;
      } catch (error) {
        retryCount++;
        console.log(`Attempt ${retryCount} failed. Retrying...`, error);
      }
    }
    throw new Error(
      `Failed to apply filter "${option}" after ${maxRetries} attempts.`,
    );
  }

  async assertCompletedHeadingVisible() {
    await waitForAssertion({
      assertion: async () => {
        await expect(this.completedHeading).toBeVisible();
      },
      onFailure: async () => {
        // Re-selecting "Completed" here is a no-op when it's already the
        // active filter: filterBy() only waits for the URL to reflect the
        // filter, and the URL already does, so it returns immediately
        // without ever forcing a new fetch. Reload instead, same as
        // openTask() above, to force one.
        console.log(
          'Completed filter not reflected yet, reloading and retrying...',
        );
        await this.reloadPage();
      },
    });
  }

  async scrollToLastTask(name: string) {
    await this.page.getByText(name).last().scrollIntoViewIfNeeded();
  }

  async scrollToFirstTask(name: string) {
    await this.page.getByText(name).first().scrollIntoViewIfNeeded();
  }

  goToTaskDetails(taskKey: string) {
    return this.page.goto(`/tasklist/${taskKey}`);
  }

  private getTaskCards(task: TaskCard): Locator {
    let taskCards = this.taskCards.filter({
      has: this.page.getByText(task.name, {exact: true}),
    });

    if (task.assignee) {
      taskCards = taskCards.filter({
        has: this.page.getByText(task.assignee, {exact: true}),
      });
    }

    return taskCards;
  }

  async assertTaskCardsPresent(
    tasks: TaskCard[],
    options: {expectedCount?: number} = {},
  ): Promise<void> {
    const {expectedCount} = options;

    for (const task of tasks) {
      const taskCards = this.getTaskCards(task);

      if (expectedCount === undefined) {
        await expect(taskCards.first()).toBeVisible();
      } else {
        await expect(taskCards).toHaveCount(expectedCount);
      }
    }
  }

  async assertTaskCardsAbsent(tasks: TaskCard[]): Promise<void> {
    for (const task of tasks) {
      await expect(this.getTaskCards(task)).toHaveCount(0);
    }
  }

  async listedTaskKeys(): Promise<string[]> {
    const hrefs = await this.taskCards
      .getByRole('link')
      .evaluateAll((links) =>
        links.map((link) => link.getAttribute('href') ?? ''),
      );
    return hrefs.map((href) => href.match(/\/tasklist\/(\d+)/)?.[1] ?? href);
  }

  /**
   * Asserts the whole list, in any order. Only usable under a filter that no
   * other test's tasks can match.
   */
  async assertListedTasks(userTaskKeys: string[]): Promise<void> {
    await expect
      .poll(async () => (await this.listedTaskKeys()).sort(), {timeout: 30000})
      .toEqual([...userTaskKeys].sort());
  }

  async reloadPage(): Promise<void> {
    await this.page.reload();
  }
}

export {TaskPanelPage};
