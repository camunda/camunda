/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {render, waitFor} from 'modules/testing-library';
import {createMemoryRouter, RouterProvider} from 'react-router-dom';
import {QueryClientProvider} from '@tanstack/react-query';
import {getMockQueryClient} from 'modules/react-query/mockQueryClient';
import {Paths} from 'modules/Routes';
import {mockFetchProcessInstance} from 'modules/mocks/api/v2/processInstances/fetchProcessInstance';
import {mockFetchProcessInstanceWaitStateStatistics} from 'modules/mocks/api/v2/processInstances/fetchProcessInstanceWaitStateStatistics';
import {createProcessInstance} from 'modules/testUtils';
import {DefaultTabRedirect} from './DefaultTabRedirect';

const PROCESS_INSTANCE_ID = '123';

const mountRouterAt = (initialPath: string) => {
  const router = createMemoryRouter(
    [
      {
        path: Paths.processInstance(undefined, true),
        children: [
          {path: Paths.processInstanceVariables({isRelative: true})},
          {path: Paths.processInstanceDetails({isRelative: true})},
          {path: Paths.processInstanceIncidents({isRelative: true})},
          {path: '*', element: <DefaultTabRedirect />},
        ],
      },
    ],
    {initialEntries: [initialPath]},
  );

  render(
    <QueryClientProvider client={getMockQueryClient()}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );

  return router;
};

describe('<DefaultTabRedirect />', () => {
  beforeEach(() => {
    mockFetchProcessInstanceWaitStateStatistics().withSuccess({items: []});
  });

  it('should redirect an unknown tab to the incidents tab', async () => {
    mockFetchProcessInstance().withSuccess(
      createProcessInstance({
        processInstanceKey: PROCESS_INSTANCE_ID,
        hasIncident: true,
      }),
    );

    const router = mountRouterAt(
      `${Paths.processInstance(PROCESS_INSTANCE_ID)}/unknown-tab?foo=bar`,
    );

    await waitFor(() =>
      expect(router.state.location.pathname).toBe(
        Paths.processInstanceIncidents({
          processInstanceId: PROCESS_INSTANCE_ID,
        }),
      ),
    );
    expect(router.state.location.search).toBe('?foo=bar');
  });

  it('should redirect an unknown tab to the variables tab', async () => {
    mockFetchProcessInstance().withSuccess(
      createProcessInstance({
        processInstanceKey: PROCESS_INSTANCE_ID,
        hasIncident: false,
      }),
    );

    const router = mountRouterAt(
      `${Paths.processInstance(PROCESS_INSTANCE_ID)}/unknown-tab`,
    );

    await waitFor(() =>
      expect(router.state.location.pathname).toBe(
        Paths.processInstanceVariables({
          processInstanceId: PROCESS_INSTANCE_ID,
        }),
      ),
    );
  });
});
