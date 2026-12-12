export class SessionClient {
  constructor(send = (...args) => fetch(...args)) {
    this.send = send;
    this.account = null;
    this.lastActivity = -Infinity;
    this.onExpiry = () => {};
  }

  async response(path, options = {}) {
    const method = options.method || 'GET';
    const headers = {Accept:'application/json', ...options.headers};
    if (this.account && method !== 'GET' && method !== 'HEAD') headers['X-CSRF-Token'] = this.account.csrfToken;
    const response = await this.send(path,{...options, method, headers, credentials:'same-origin', cache:'no-store'});
    if (response.status === 401 && this.account) {
      this.account = null;
      this.lastActivity = -Infinity;
      this.onExpiry();
    }
    if (response.status === 403 && this.account && path !== '/api/account') {
      const previous = this.account;
      try {
        const current = await this.request('/api/account');
        if (current && this.account === previous) {
          this.account = current;
          if (JSON.stringify(current.authorities) !== JSON.stringify(previous.authorities)
              || current.canChangePassword !== previous.canChangePassword) this.onPermissionsChanged?.();
        }
      } catch { /* The original request still returns its own denial. */ }
    }
    return response;
  }

  async request(path, method = 'GET', data, extraHeaders = {}) {
    const headers = {...extraHeaders};
    let body;
    if (data instanceof URLSearchParams) {
      headers['Content-Type'] = 'application/x-www-form-urlencoded';
      body = data.toString();
    } else if (data !== undefined) {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify(data);
    }
    const reply = await this.response(path,{method, headers, body});
    const text = await reply.text();
    let json;
    try { json = text ? JSON.parse(text) : null; } catch { json = null; }
    if (!reply.ok) throw Object.assign(new Error(json?.error || (reply.status === 403 ? 'Access denied' : 'Request failed (' + reply.status + ')')), {status:reply.status, field:json?.field});
    return json;
  }

  async activity() {
    if (!this.account || Date.now() - this.lastActivity < 1000) return;
    this.lastActivity = Date.now();
    await this.request('/api/session/activity','POST');
  }

  async refreshIdentity() {
    this.account = await this.request('/api/account');
    return this.account;
  }
}
export const client = new SessionClient();
