import { useQuery } from '@tanstack/react-query';
import { api } from '../api/client';
import type { DemoAccount, DemoAccounts } from '../api/types';
import { ROLE_NAMES } from './roles';

// The quick sign-in of the demo (issue #38). The server lists the demo Members, and their password,
// only under its profile `demo`; under any other profile the call fails and the sign-in page shows
// the form alone. The client holds no demo username or password of its own.

export const demoAccountsQueryKey = ['demo', 'accounts'] as const;

/** GET /api/demo/accounts, or `null` when the server has no demo profile (401, 404) or fails. */
export async function fetchDemoAccounts(): Promise<DemoAccounts | null> {
  try {
    return await api.get<DemoAccounts>('/api/demo/accounts');
  } catch {
    return null;
  }
}

export function useDemoAccounts() {
  return useQuery({ queryKey: demoAccountsQueryKey, queryFn: fetchDemoAccounts, staleTime: Infinity });
}

/** "Alice Chen, Manager, Platform": the name, the roles besides Member, and the Team. */
export function describeDemoAccount(account: DemoAccount): string {
  return [account.name, ...account.roles.map((role) => ROLE_NAMES[role]), account.team.name].join(', ');
}
