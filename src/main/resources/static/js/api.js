export const KEYCLOAK_TOKEN_URL = 'http://localhost:8180/realms/aiops/protocol/openid-connect/token';
export const API_BB_QUERY = '/api/blackboard/query';
export const API_BB_SESSION = '/api/blackboard/sessions';
export const API_BB_EPISODES = '/api/blackboard/episodes';

export const state = {
  accessToken: localStorage.getItem('geotime_jwt') || '',
  activeSessionId: localStorage.getItem('active_chat_session') || '',
  temporalRuns: JSON.parse(localStorage.getItem('temporal_runs') || '[]'),
};

export function setAccessToken(token) {
  state.accessToken = token || '';
  if (state.accessToken) {
    localStorage.setItem('geotime_jwt', state.accessToken);
  } else {
    localStorage.removeItem('geotime_jwt');
  }
}

export function setActiveSessionId(sessionId) {
  state.activeSessionId = sessionId || '';
  if (state.activeSessionId) {
    localStorage.setItem('active_chat_session', state.activeSessionId);
  } else {
    localStorage.removeItem('active_chat_session');
  }
}

export function recordTemporalRun(run) {
  state.temporalRuns.unshift(run);
  state.temporalRuns = state.temporalRuns.slice(0, 25);
  localStorage.setItem('temporal_runs', JSON.stringify(state.temporalRuns));
}

export function updateLatestTemporalRun(wfId, status, version) {
  if (state.temporalRuns[0] && state.temporalRuns[0].wfId === wfId) {
    state.temporalRuns[0].status = status;
    state.temporalRuns[0].version = version;
    localStorage.setItem('temporal_runs', JSON.stringify(state.temporalRuns));
  }
}

export function esc(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

export function authHeaders() {
  return state.accessToken
    ? { 'Content-Type': 'application/json', 'Authorization': `Bearer ${state.accessToken}` }
    : { 'Content-Type': 'application/json' };
}

export async function fetchSession(sessionId) {
  return fetch(`${API_BB_SESSION}/${encodeURIComponent(sessionId)}`, {
    headers: authHeaders(),
  });
}
