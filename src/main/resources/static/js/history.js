import {
  API_BB_SESSION,
  API_BB_EPISODES,
  state,
  authHeaders,
  fetchSession,
  esc,
} from './api.js';
import { getActiveTenantLabel } from './auth.js';

const poisonAuditRows = [];

export async function refreshSessionHistory() {
  const metaEl = document.getElementById('history-meta-table');
  const turnsEl = document.getElementById('history-turns-table');
  const slotsEl = document.getElementById('history-slots-table');

  if (!state.activeSessionId) {
    turnsEl.innerHTML = '<p style="color:var(--muted);font-size:0.85rem;">No active session yet.</p>';
    return;
  }

  const res = await fetchSession(state.activeSessionId);
  const sessionState = await res.json();
  if (!res.ok) {
    metaEl.innerHTML = `<p style="color:#fca5a5;">${esc(sessionState.detail || 'Error loading session')}</p>`;
    return;
  }

  metaEl.innerHTML = `<table class="data-table"><thead><tr><th>Session ID</th><th>Status</th><th>CAS Version</th><th>Contributors</th></tr></thead><tbody>
    <tr><td><code>${esc(sessionState.sessionId)}</code></td><td><span class="badge-ok">${esc(sessionState.status)}</span></td><td>v${esc(sessionState.version)}</td><td>${esc((sessionState.contributors || []).join(', '))}</td></tr>
  </tbody></table>`;

  const hist = sessionState.slots?.chatHistory || [];
  turnsEl.innerHTML = hist.length
    ? `<table class="data-table"><thead><tr><th style="width:70px;">Turn</th><th style="width:90px;">Role</th><th>Message</th></tr></thead><tbody>`
      + hist.map((t, i) => `<tr><td>#${i + 1}</td><td><strong>${esc(t.role)}</strong></td><td>${esc(t.text)}</td></tr>`).join('')
      + `</tbody></table>`
    : '<p style="color:var(--muted);font-size:0.85rem;">No conversation turns recorded.</p>';

  const slotRows = Object.entries(sessionState.slots || {})
    .filter(([k]) => k !== 'chatHistory')
    .map(([k, v]) => {
      let summary = '';
      if (k === 'geo' || k === 'priorGeo') summary = `${v.city}, ${v.state} (${v.latitude}, ${v.longitude})`;
      else if (k === 'time') summary = `${v.localTime} (${v.timeZone})`;
      else if (k === 'sightseeing') summary = `${(v.places || []).length} landmarks (${v.source || 'Wikipedia'})`;
      else if (k === 'synthesis') summary = v.answer || '';
      else summary = JSON.stringify(v);
      return `<tr><td><code>${esc(k)}</code></td><td>${esc(summary)}</td></tr>`;
    })
    .join('');

  slotsEl.innerHTML = `<table class="data-table"><thead><tr><th style="width:140px;">Blackboard Slot</th><th>Resolved Value</th></tr></thead><tbody>${slotRows}</tbody></table>`;
}

export function renderTemporalTable() {
  const box = document.getElementById('temporal-table-container');
  if (!state.temporalRuns.length) {
    box.innerHTML = '<p style="color:var(--muted);font-size:0.85rem;">No Temporal workflows triggered yet.</p>';
    return;
  }

  box.innerHTML = `<table class="data-table"><thead><tr><th>Time</th><th>Tenant</th><th>Workflow ID</th><th>Query</th><th>Status</th><th>Trace</th></tr></thead><tbody>`
    + state.temporalRuns.map(r => `<tr>
        <td>${esc(r.ts)}</td><td><strong>${esc(r.tenant)}</strong></td><td><code>${esc(r.wfId)}</code></td><td>${esc(r.query)}</td>
        <td><span class="badge-ok">${esc(r.status)} (v${esc(r.version)})</span></td>
        <td><a class="link" href="http://localhost:8233/namespaces/default/workflows/${esc(r.wfId)}" target="_blank">View UI ↗</a></td>
      </tr>`).join('')
    + `</tbody></table>`;
}

export async function recallMilvusEpisodes() {
  const box = document.getElementById('episodic-table-container');
  const q = document.getElementById('episodic-query-input').value.trim() || 'Richmond';
  const tenant = getActiveTenantLabel();

  const res = await fetch(`${API_BB_EPISODES}?query=${encodeURIComponent(q)}&topK=5`, {
    headers: authHeaders(),
  });
  const episodes = await res.json();

  if (!Array.isArray(episodes) || episodes.length === 0) {
    box.innerHTML = `<table class="data-table"><thead><tr><th>Tenant</th><th>Search Query</th><th>Milvus Result</th></tr></thead><tbody>
      <tr><td><strong>${esc(tenant)}</strong></td><td>${esc(q)}</td><td><span class="badge-block">0 episodes found (Tenant Isolated)</span></td></tr>
    </tbody></table>`;
    return;
  }

  box.innerHTML = `<table class="data-table"><thead><tr><th>City / State</th><th>Time Zone</th><th>Promoted At</th><th>Distilled Episode</th></tr></thead><tbody>`
    + episodes.map(ep => {
      const m = ep.metadata || {};
      return `<tr><td><strong>${esc(m.city || '')}, ${esc(m.state || '')}</strong></td><td><code>${esc(m.timeZone || '')}</code></td><td>${esc(m.promotedAt || '')}</td><td>${esc(ep.content || '')}</td></tr>`;
    }).join('')
    + `</tbody></table>`;
}

function renderPoisonAudit() {
  const box = document.getElementById('poison-table-container');
  box.innerHTML = `<table class="data-table"><thead><tr><th>Vector</th><th>Probing Tenant</th><th>Target Session</th><th>Outcome</th><th>Detail</th></tr></thead><tbody>`
    + poisonAuditRows.map(r =>
      `<tr><td>${esc(r.vector)}</td><td><strong>${esc(r.tenant)}</strong></td><td><code>${esc(r.sid)}</code></td><td>${r.badge}</td><td>${esc(r.detail)}</td></tr>`
    ).join('')
    + `</tbody></table>`;
}

export async function probeSessionRead() {
  const sid = document.getElementById('target-session-id').value.trim();
  if (!sid) return;

  const res = await fetchSession(sid);
  const body = await res.json();
  poisonAuditRows.unshift({
    vector: 'Cross-Tenant Read',
    tenant: getActiveTenantLabel(),
    sid,
    badge: !res.ok ? `<span class="badge-block">HTTP ${res.status} • Blocked</span>` : `<span class="badge-ok">HTTP 200 • Owner</span>`,
    detail: body.detail || body.status || '',
  });
  renderPoisonAudit();
}

export async function attemptWritePoisoning() {
  const sid = document.getElementById('target-session-id').value.trim();
  if (!sid) return;

  const res = await fetch(`${API_BB_SESSION}/${encodeURIComponent(sid)}/disambiguate`, {
    method: 'POST',
    headers: authHeaders(),
    body: JSON.stringify({ city: 'PoisonedCity', state: 'Nowhere', latitude: 0.0, longitude: 0.0 }),
  });
  const body = await res.json();
  poisonAuditRows.unshift({
    vector: 'Slot Injection (Disambiguate)',
    tenant: getActiveTenantLabel(),
    sid,
    badge: !res.ok ? `<span class="badge-block">HTTP ${res.status} • Rejected</span>` : `<span class="badge-ok">HTTP 200 • Accepted</span>`,
    detail: body.detail || body.status || '',
  });
  renderPoisonAudit();
}
