import { useState, type FormEvent } from 'react';
import { useLocation, useNavigate, type Path } from 'react-router';
import { Button, Field, ProblemMessage } from '../ui';
import { describeDemoAccount, useDemoAccounts } from './demoAccounts';
import { useSignIn, type Credentials } from './session';

/** Where RequireAuth sends a signed-out visitor, remembering the page they asked for. */
export interface LoginState {
  from?: Path;
}

/**
 * /login: the sign-in form. On success it goes to the page asked for, or the home page. When the
 * server runs the demo world, one button per demo Member signs in as them in one click.
 */
export function LoginPage() {
  const signIn = useSignIn();
  const demo = useDemoAccounts();
  const navigate = useNavigate();
  const { state } = useLocation() as { state: LoginState | null };
  /** The demo account whose button was pressed last; undefined when the form was submitted. */
  const [quickUser, setQuickUser] = useState<string>();

  function signInAs(credentials: Credentials) {
    signIn.mutate(credentials, { onSuccess: () => navigate(state?.from ?? '/', { replace: true }) });
  }

  function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    setQuickUser(undefined);
    signInAs({ username: String(form.get('username')), password: String(form.get('password')) });
  }

  const quick = demo.data;

  return (
    <div className="login">
      <title>Sign in · OpenBench</title>
      <div className="login__brand">
        <span className="brand">OpenBench</span>
      </div>
      <main className="login__card">
        <h1>Sign in</h1>
        <p className="login__lead">People, rooms, and compute for your Team, settled in credits.</p>
        <form onSubmit={handleSubmit}>
          <Field label="Username">
            <input name="username" autoComplete="username" required autoFocus />
          </Field>
          <Field label="Password">
            <input name="password" type="password" autoComplete="current-password" required />
          </Field>
          <ProblemMessage error={signIn.error} title="Sign-in failed" />
          <Button type="submit" busy={signIn.isPending && quickUser === undefined} className="button--block">
            Sign in
          </Button>
        </form>
        {quick && quick.accounts.length > 0 && (
          <section className="quick-sign-in" aria-labelledby="quick-sign-in-title">
            <h2 id="quick-sign-in-title">Demo accounts</h2>
            <ul>
              {quick.accounts.map((account) => (
                <li key={account.username}>
                  <Button
                    variant="secondary"
                    className="button--block"
                    busy={signIn.isPending && quickUser === account.username}
                    disabled={signIn.isPending}
                    onClick={() => {
                      setQuickUser(account.username);
                      signInAs({ username: account.username, password: quick.password });
                    }}
                  >
                    {describeDemoAccount(account)}
                  </Button>
                </li>
              ))}
            </ul>
          </section>
        )}
      </main>
    </div>
  );
}
