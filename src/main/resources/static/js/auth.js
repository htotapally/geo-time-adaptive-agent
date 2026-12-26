import {
  KEYCLOAK_TOKEN_URL,
  state,
  setAccessToken,
  setActiveSessionId,
  esc,
} from './api.js';

export function parseJwt(token) {
  try {
    return JSON.parse(atob(token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')));
  } catch {
    return null;
  }
}

export function getActiveTenantLabel() {
  const claims = state.accessToken ? parseJwt(state.accessToken) : null;
  return claims ? (claims.preferred_username || claims.sub) : 'anonymous';
}

export function syncAuthUi(autoNavigate = false, onNavigate = null) {
  const claims = state.accessToken ? parseJwt(state.accessToken) : null;
  const dot = document.getElementById('status-dot');
  const hdr = document.getElementById('header-user');
  const tbl = document.getElementById('jwt-status-table');

  if (!claims || (claims.exp && claims.exp * 1000 <= Date.now())) {
    setAccessToken('');
    dot.classList.remove('online');
    hdr.textContent = 'Signed Out';
    tbl.innerHTML = '';
    return;
  }

  const uname = claims.preferred_username || claims.sub;
  dot.classList.add('online');
  hdr.textContent = uname;
  tbl.innerHTML = `<table class="data-table"><thead><tr><th>Claim</th><th>Value</th></tr></thead><tbody>
    <tr><td>Username</td><td><strong>${esc(uname)}</strong></td></tr>
    <tr><td>Tenant Namespace (sub)</td><td><code>${esc(claims.sub)}</code></td></tr>
    <tr><td>Expires</td><td>${esc(new Date(claims.exp * 1000).toLocaleTimeString())}</td></tr>
  </tbody></table>`;

  if (autoNavigate && typeof onNavigate === 'function') {
    onNavigate('chat');
  }
}

export async function loginKeycloak(onNavigate) {
  const username = document.getElementById('login-username').value.trim();
  const password = document.getElementById('login-password').value;
  const btn = document.getElementById('login-btn');

  btn.disabled = true;
  btn.textContent = 'Signing in...';
  try {
    const res = await fetch(KEYCLOAK_TOKEN_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({
        grant_type: 'password',
        client_id: 'geotime-ui',
        username,
        password,
      }),
    });
    const data = await res.json();
    if (!res.ok || !data.access_token) {
      throw new Error(data.error_description || `HTTP ${res.status}`);
    }
    setAccessToken(data.access_token);
    syncAuthUi(true, onNavigate);
  } catch (err) {
    document.getElementById('jwt-status-table').innerHTML =
      `<p style="color:#fca5a5;font-size:0.85rem;">Login failed: ${esc(err.message)}</p>`;
  } finally {
    btn.disabled = false;
    btn.textContent = 'Sign In';
  }
}

export async function quickLogin(username, password, onNavigate) {
  document.getElementById('login-username').value = username;
  document.getElementById('login-password').value = password;
  await loginKeycloak(onNavigate);
}

export function logoutUser(onNavigate) {
  setAccessToken('');
  setActiveSessionId('');
  document.getElementById('session-indicator').textContent = 'Session: New conversation';
  document.getElementById('history-meta-table').innerHTML = '';
  document.getElementById('history-turns-table').innerHTML =
    '<p style="color:var(--muted);font-size:0.85rem;">Signed out. Start a conversation after signing in.</p>';
  document.getElementById('history-slots-table').innerHTML = '';
  syncAuthUi(false);
  if (typeof onNavigate === 'function') {
    onNavigate('login');
  }
}
