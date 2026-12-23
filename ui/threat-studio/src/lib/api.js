import { currentTenant, sessionEnded } from './bootstrap';

export class ApiError extends Error {
  constructor(message, status, body) {
    super(message);
    this.status = status;
    this.body = body;
  }
}

function errorMessage(body, status) {
  if (!body) return `request failed with status ${status}`;
  if (typeof body === 'string') return body.substring(0, 300);
  return body.error_description || body.message || body.error || body['Otoroshi-Error'] || JSON.stringify(body).substring(0, 300);
}

// every call goes through the backoffice session: the admin api is reached through `/bo/api/proxy`
// which applies the tenant/teams rights of the logged user
export async function request(method, url, body, opts = {}) {
  const headers = {
    Accept: 'application/json',
    'Otoroshi-Tenant': currentTenant(),
    ...(opts.headers || {}),
  };
  const init = { method, headers, credentials: 'include', redirect: 'manual', signal: opts.signal };
  if (body !== undefined) {
    headers['Content-Type'] = opts.contentType || 'application/json';
    init.body = typeof body === 'string' ? body : JSON.stringify(body);
  }
  const res = await fetch(url, init);
  if (sessionEnded(res)) {
    // the page itself is sent to the login
    window.location.reload();
    throw new ApiError('your session has ended', 401, null);
  }
  if (opts.raw) return res;
  const text = await res.text();
  let parsed = null;
  try {
    parsed = text ? JSON.parse(text) : null;
  } catch (e) {
    parsed = text;
  }
  if (!res.ok) {
    throw new ApiError(errorMessage(parsed, res.status), res.status, parsed);
  }
  return parsed;
}

export const api = {
  get: (url, opts) => request('GET', url, undefined, opts),
  post: (url, body, opts) => request('POST', url, body, opts),
  put: (url, body, opts) => request('PUT', url, body, opts),
  patch: (url, body, opts) => request('PATCH', url, body, opts),
  delete: (url, opts) => request('DELETE', url, undefined, opts),
};

export const STUDIO_API = '/extensions/cloud-apim/extensions/waf/studio';
export const EXT_API = '/extensions/cloud-apim/extensions/waf';
export const ADMIN_API = '/bo/api/proxy';
export const ENTITIES_API = '/bo/api/proxy/apis/waf.extensions.cloud-apim.com/v1';
