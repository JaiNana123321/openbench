import { screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { alice } from '../test/members';
import { json, mockApi, problem, session } from '../test/mockApi';
import { renderApp } from '../test/renderApp';

describe('LoginPage', () => {
  it('gets /api/me first, posts a form-encoded body with the CSRF header, and goes home', async () => {
    let signedIn = false;
    const server = mockApi({
      'GET /api/me': () => session(signedIn ? alice : null)(),
      'POST /api/login': () => {
        signedIn = true;
        return json(alice);
      },
    });
    const { user } = renderApp('/login');

    await user.type(screen.getByLabelText('Username'), 'alice');
    await user.type(screen.getByLabelText('Password'), 'demo');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    expect(await screen.findByRole('heading', { name: 'Welcome, Alice Chen' })).toBeInTheDocument();
    const calls = server.calls.filter((call) => call.path !== '/api/demo/accounts');
    expect(calls.slice(0, 2).map((call) => `${call.method} ${call.path}`)).toEqual([
      'GET /api/me',
      'POST /api/login',
    ]);
    const [login] = server.callsTo('POST /api/login');
    expect(login.headers.get('Content-Type')).toBe('application/x-www-form-urlencoded');
    expect(login.body).toBe('username=alice&password=demo');
    expect(login.headers.get('X-XSRF-TOKEN')).toBe('csrf-token-1');
  });

  it('shows the detail of a 401 and stays on the page', async () => {
    mockApi({
      'GET /api/me': session(null),
      'POST /api/login': problem(401, 'BAD_CREDENTIALS', 'The username or password is wrong.'),
    });
    const { user, router } = renderApp('/login');

    await user.type(screen.getByLabelText('Username'), 'alice');
    await user.type(screen.getByLabelText('Password'), 'not-demo');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    expect(await screen.findByText('The username or password is wrong.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Sign in' })).toBeEnabled();
    expect(router.state.location.pathname).toBe('/login');
  });

  it('shows the wait of a throttled sign-in (429 SIGN_IN_THROTTLED)', async () => {
    mockApi({
      'GET /api/me': session(null),
      'POST /api/login': problem(429, 'SIGN_IN_THROTTLED', 'Too many failed sign-ins. Try again in 30 seconds.'),
    });
    const { user, router } = renderApp('/login');

    await user.type(screen.getByLabelText('Username'), 'alice');
    await user.type(screen.getByLabelText('Password'), 'demo');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Sign-in failedToo many failed sign-ins. Try again in 30 seconds.',
    );
    expect(screen.getByRole('button', { name: 'Sign in' })).toBeEnabled();
    expect(router.state.location.pathname).toBe('/login');
  });

  describe('quick sign-in (server profile demo)', () => {
    const accounts = {
      password: 'demo',
      accounts: [
        { username: 'alice', name: 'Alice Chen', team: { id: 1, name: 'Platform' }, roles: ['MANAGER'] },
        { username: 'ben', name: 'Ben Ortiz', team: { id: 1, name: 'Platform' }, roles: [] },
        { username: 'erin', name: 'Erin Walsh', team: { id: 3, name: 'Operations' }, roles: ['PLANNER'] },
      ],
    };

    it('offers one button per demo account', async () => {
      mockApi({ 'GET /api/me': session(null), 'GET /api/demo/accounts': json(accounts) });
      renderApp('/login');

      const list = await screen.findByRole('region', { name: 'Demo accounts' });
      expect(within(list).getAllByRole('button').map((button) => button.textContent)).toEqual([
        'Alice Chen, Manager, Platform',
        'Ben Ortiz, Platform',
        'Erin Walsh, Capacity Planner, Operations',
      ]);
    });

    it('signs in through POST /api/login with the CSRF header when a button is clicked', async () => {
      let signedIn = false;
      const server = mockApi({
        'GET /api/me': () => session(signedIn ? alice : null)(),
        'GET /api/demo/accounts': json(accounts),
        'POST /api/login': () => {
          signedIn = true;
          return json(alice);
        },
      });
      const { user } = renderApp('/login');

      await user.click(await screen.findByRole('button', { name: 'Alice Chen, Manager, Platform' }));

      expect(await screen.findByRole('heading', { name: 'Welcome, Alice Chen' })).toBeInTheDocument();
      const [login] = server.callsTo('POST /api/login');
      expect(login.headers.get('Content-Type')).toBe('application/x-www-form-urlencoded');
      expect(login.body).toBe('username=alice&password=demo');
      expect(login.headers.get('X-XSRF-TOKEN')).toBe('csrf-token-1');
    });

    it.each([
      [404, 'NOT_FOUND', 'This was not found.'],
      [401, 'UNAUTHENTICATED', 'Sign in to continue.'],
    ])('shows the form alone when the list answers %i', async (status, code, detail) => {
      const server = mockApi({
        'GET /api/me': session(null),
        'GET /api/demo/accounts': problem(status, code, detail),
      });
      renderApp('/login');

      await waitFor(() => expect(server.callsTo('GET /api/demo/accounts')).toHaveLength(1));
      expect(await screen.findByLabelText('Username')).toBeInTheDocument();
      expect(screen.queryByRole('region', { name: 'Demo accounts' })).not.toBeInTheDocument();
      expect(screen.getAllByRole('button').map((button) => button.textContent)).toEqual(['Sign in']);
    });
  });

  it('returns to the page the guard sent the visitor from', async () => {
    let signedIn = false;
    mockApi({
      'GET /api/me': () => session(signedIn ? alice : null)(),
      'POST /api/login': () => {
        signedIn = true;
        return json(alice);
      },
    });
    const { user, router } = renderApp('/no-such-page');

    await user.type(await screen.findByLabelText('Username'), 'alice');
    await user.type(screen.getByLabelText('Password'), 'demo');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    expect(await screen.findByRole('heading', { name: 'Page not found' })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe('/no-such-page');
  });
});
