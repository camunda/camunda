/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {render, screen} from 'modules/testing-library';
import {MemoryRouter, Route, Routes} from 'react-router';
import {AuthorizationCheck} from './AuthorizationCheck';
import {AuthenticationCheck} from './AuthenticationCheck';
import {QueryClientProvider} from '@tanstack/react-query';
import {getMockQueryClient} from 'modules/react-query/mockQueryClient';
import {Paths} from 'modules/Routes';
import {createUser} from 'modules/testUtils';
import {mockMe} from 'modules/mocks/api/v2/me';
import {mockServer} from 'modules/mock-server/node';
import {http, HttpResponse} from 'msw';
import {endpoints} from '@camunda/camunda-api-zod-schemas/8.10';
import {useProcessDefinitionsSearch} from 'modules/queries/processDefinitions/useProcessDefinitionsSearch';
import {useCurrentUser} from 'modules/queries/useCurrentUser';

const FORBIDDEN_CONTENT = 'Forbidden content';
const AUTHORIZED_CONTENT = 'Authorized content';
const LOGIN_CONTENT = 'Login content';
const CSRF_TOKEN = 'csrf-token-of-the-current-session';

const ProcessDefinitionNames: React.FC = () => {
  const {data: processDefinitions} = useProcessDefinitionsSearch();

  return (
    <ul>
      {processDefinitions?.map(({processDefinitionKey, name}) => (
        <li key={processDefinitionKey}>{name}</li>
      ))}
    </ul>
  );
};

const ContentUsingCurrentUser: React.FC = () => {
  useCurrentUser();

  return <h1>{AUTHORIZED_CONTENT}</h1>;
};

const mockCsrfProtectedServer = () => {
  mockServer.use(
    http.get(
      endpoints.getCurrentUser.getUrl(),
      () =>
        HttpResponse.json(createUser({authorizedComponents: ['operate']}), {
          headers: {'X-CSRF-TOKEN': CSRF_TOKEN},
        }),
      {once: true},
    ),
    http.post(endpoints.queryProcessDefinitions.getUrl(), ({request}) =>
      request.headers.get('X-CSRF-TOKEN') === CSRF_TOKEN
        ? HttpResponse.json({
            items: [
              {processDefinitionKey: '2251799813685249', name: 'Order process'},
            ],
            page: {totalItems: 1},
          })
        : new HttpResponse(null, {status: 401}),
    ),
  );
};

const getWrapper = () => {
  const mockClient = getMockQueryClient();

  type Props = {
    children?: React.ReactNode;
  };

  const Wrapper: React.FC<Props> = ({children}) => {
    return (
      <QueryClientProvider client={mockClient}>
        <MemoryRouter>
          <Routes>
            <Route
              path={Paths.forbidden()}
              element={<h1>{FORBIDDEN_CONTENT}</h1>}
            />
            <Route path={Paths.login()} element={<h1>{LOGIN_CONTENT}</h1>} />
            <Route path="*" element={children} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>
    );
  };

  return Wrapper;
};

describe('<AuthorizationCheck />', () => {
  beforeEach(() => {
    mockMe().withSuccess(createUser({authorizedComponents: ['operate']}));
  });

  it('should show the provided content', async () => {
    mockMe().withSuccess(createUser({authorizedComponents: ['operate']}));

    render(
      <AuthorizationCheck>
        <h1>{AUTHORIZED_CONTENT}</h1>
      </AuthorizationCheck>,
      {wrapper: getWrapper()},
    );

    expect(await screen.findByText(AUTHORIZED_CONTENT)).toBeInTheDocument();
  });

  it('should redirect when user is not authorized', async () => {
    mockMe().withSuccess(createUser({authorizedComponents: ['tasklist']}));

    render(
      <AuthorizationCheck>
        <h1>{AUTHORIZED_CONTENT}</h1>
      </AuthorizationCheck>,
      {wrapper: getWrapper()},
    );

    expect(await screen.findByText(FORBIDDEN_CONTENT)).toBeInTheDocument();
  });

  it('should send the CSRF token with the first request of a new tab', async () => {
    sessionStorage.clear();
    mockCsrfProtectedServer();

    render(
      <AuthenticationCheck redirectPath={Paths.login()}>
        <AuthorizationCheck>
          <ProcessDefinitionNames />
        </AuthorizationCheck>
      </AuthenticationCheck>,
      {wrapper: getWrapper()},
    );

    expect(await screen.findByText('Order process')).toBeInTheDocument();
    expect(screen.queryByText(LOGIN_CONTENT)).not.toBeInTheDocument();
  });

  it('should send the CSRF token of the current session instead of one from a previous session', async () => {
    sessionStorage.setItem('X-CSRF-TOKEN', 'csrf-token-of-a-previous-session');
    mockCsrfProtectedServer();

    render(
      <AuthenticationCheck redirectPath={Paths.login()}>
        <AuthorizationCheck>
          <ProcessDefinitionNames />
        </AuthorizationCheck>
      </AuthenticationCheck>,
      {wrapper: getWrapper()},
    );

    expect(await screen.findByText('Order process')).toBeInTheDocument();
    expect(screen.queryByText(LOGIN_CONTENT)).not.toBeInTheDocument();
  });

  it('should show the content when the current user cannot be fetched', async () => {
    mockServer.use(
      http.get(endpoints.getCurrentUser.getUrl(), () =>
        HttpResponse.json({}, {status: 500}),
      ),
    );

    render(
      <AuthorizationCheck>
        <ContentUsingCurrentUser />
      </AuthorizationCheck>,
      {wrapper: getWrapper()},
    );

    expect(await screen.findByText(AUTHORIZED_CONTENT)).toBeInTheDocument();
  });
});
