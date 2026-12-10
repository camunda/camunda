/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {render, waitFor} from 'modules/testing-library';
import {mockMe} from 'modules/mocks/api/v2/me';
import {createUser} from 'modules/testUtils';
import {App} from './index';

const renderAppAt = (url: string) => {
  window.history.replaceState(null, '', url);
  window.dispatchEvent(new PopStateEvent('popstate'));
  return render(<App />);
};

describe('<App />', () => {
  beforeAll(async () => {
    await import('./Layout/index');
    await import('./Processes/index');
    await import('./ProcessInstance');
  }, 30000);

  beforeEach(() => {
    mockMe().withSuccess(createUser({authorizedComponents: ['operate']}));
  });

  it('should redirect the deprecated instances list route to the processes route', async () => {
    renderAppAt('/instances?active=true');

    await waitFor(() => expect(window.location.pathname).toBe('/processes'));
    expect(window.location.search).toBe('?active=true');
  });

  it('should redirect the deprecated instance route to the process instance route', async () => {
    renderAppAt('/instances/1?foo=bar');

    await waitFor(() =>
      expect(window.location.pathname).toMatch(/^\/processes\/1(\/|$)/),
    );
    expect(window.location.search).toBe('?foo=bar');
  });
});
