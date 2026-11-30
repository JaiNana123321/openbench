// A minimal HTTP session for the generator: a cookie jar, the XSRF cookie dance of POST /api/login
// (README, "A quick check from the command line"), JSON in and out, and a retry on 503 (a
// transition that hit a deadlock twice) and on dropped connections.

export class HttpError extends Error {
  constructor(method, path, status, body) {
    super(`${method} ${path} answered ${status}: ${typeof body === 'string' ? body : JSON.stringify(body)}`);
    this.status = status;
    this.body = body;
    this.code = body && typeof body === 'object' ? body.code : undefined;
  }
}

export class Session {
  constructor(base, username) {
    this.base = base;
    this.username = username;
    this.cookies = new Map();
  }

  static async signIn(base, username, password) {
    const session = new Session(base, username);
    await session.request('GET', '/api/me', undefined, { expect: [401] });
    await session.request('POST', '/api/login', undefined, {
      form: new URLSearchParams({ username, password }),
    });
    session.me = await session.get('/api/me');
    return session;
  }

  get(path) {
    return this.request('GET', path);
  }

  post(path, body) {
    return this.request('POST', path, body);
  }

  put(path, body) {
    return this.request('PUT', path, body);
  }

  async request(method, path, body, { form, expect, attempts = 4 } = {}) {
    for (let attempt = 1; ; attempt++) {
      let response;
      try {
        response = await fetch(this.base + path, this.#init(method, body, form));
      } catch (error) {
        if (attempt >= attempts) throw error;
        await pause(250 * attempt);
        continue;
      }
      this.#remember(response);
      const text = await response.text();
      const parsed = text && (response.headers.get('content-type') ?? '').includes('json') ? JSON.parse(text) : text;
      const ok = expect ? expect.includes(response.status) : response.ok;
      if (ok) return parsed;
      if ((response.status === 503 || response.status === 502) && attempt < attempts) {
        await pause(250 * attempt);
        continue;
      }
      throw new HttpError(method, path, response.status, parsed);
    }
  }

  #init(method, body, form) {
    const headers = { Accept: 'application/json' };
    if (this.cookies.size) {
      headers.Cookie = [...this.cookies].map(([name, value]) => `${name}=${value}`).join('; ');
    }
    if (method !== 'GET' && this.cookies.has('XSRF-TOKEN')) {
      headers['X-XSRF-TOKEN'] = decodeURIComponent(this.cookies.get('XSRF-TOKEN'));
    }
    let payload;
    if (form) {
      headers['Content-Type'] = 'application/x-www-form-urlencoded';
      payload = form.toString();
    } else if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      payload = JSON.stringify(body);
    }
    return { method, headers, body: payload, redirect: 'manual' };
  }

  #remember(response) {
    for (const cookie of response.headers.getSetCookie()) {
      const [pair, ...attributes] = cookie.split(';');
      const at = pair.indexOf('=');
      const name = pair.slice(0, at).trim();
      const value = pair.slice(at + 1).trim();
      const expired = attributes.some((attribute) => /^\s*max-age=0\s*$/i.test(attribute));
      if (expired || value === '') this.cookies.delete(name);
      else this.cookies.set(name, value);
    }
  }
}

export function pause(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** Runs fn over the items with at most `limit` calls in flight; returns the results in order. */
export async function pool(items, limit, fn) {
  const results = new Array(items.length);
  let next = 0;
  async function worker() {
    while (next < items.length) {
      const index = next++;
      results[index] = await fn(items[index], index);
    }
  }
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  return results;
}
