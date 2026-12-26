import {
  API_BB_QUERY,
  API_BB_SESSION,
  state,
  setActiveSessionId,
  recordTemporalRun,
  updateLatestTemporalRun,
  authHeaders,
  fetchSession,
  esc,
} from './api.js';
import { getActiveTenantLabel, logoutUser } from './auth.js';

let _modalCtx = null;

export function startNewChat() {
  setActiveSessionId('');
  document.getElementById('session-indicator').textContent = 'Session: New conversation';
  document.getElementById('chat-feed').innerHTML =
    '<div class="bubble bubble-ai">Started a fresh multi-turn session. Ask me about any U.S. city!</div>';
}

function appendUserBubble(text) {
  const box = document.getElementById('chat-feed');
  const div = document.createElement('div');
  div.className = 'bubble bubble-user';
  div.textContent = text;
  box.appendChild(div);
  box.scrollTop = box.scrollHeight;
}

function appendAgentHtml(html) {
  const box = document.getElementById('chat-feed');
  const div = document.createElement('div');
  div.className = 'bubble bubble-ai';
  div.innerHTML = html;
  box.appendChild(div);
  box.scrollTop = box.scrollHeight;
  return div;
}

function renderResolvedBubble(bubble, sessionState, traceUrl) {
  const syn = sessionState.slots?.synthesis || {};
  const stops = (syn.stops && syn.stops.length) ? syn.stops : (sessionState.slots?.time?.stops || []);
  const places = (syn.places && syn.places.length) ? syn.places : (sessionState.slots?.sightseeing?.places || []);
  const chips = (sessionState.contributors || []).map(c => `<span class="tag">${esc(c)}</span>`).join('');

  let bodyHtml = '';
  if (stops.length > 1) {
    const rows = stops.map((st, idx) => {
      const label = `${st.city}, ${st.state}`;
      const cityPlaces = places.filter(p => (p.city || '').toLowerCase() === label.toLowerCase());
      const links = cityPlaces.length
        ? cityPlaces.map(p => `<a class="link" href="${esc(p.url)}" target="_blank">${esc(p.name)} ↗</a>`).join('<br/>')
        : '—';
      return `<tr><td>#${idx + 1}</td><td><strong>${esc(label)}</strong></td><td>${esc(st.localTime)}</td><td><code>${esc(st.timeZone)}</code></td><td>${links}</td></tr>`;
    }).join('');
    bodyHtml = `<div style="margin-bottom:0.4rem;">Planned <strong>${stops.length}-stop route</strong> with live local times and landmarks:</div>
      <table class="data-table"><thead><tr><th style="width:55px;">Stop</th><th>City &amp; State</th><th>Local Time</th><th>Zone</th><th>Sightseeing</th></tr></thead><tbody>${rows}</tbody></table>`;
  } else {
    const cards = places.map(p =>
      `<div class="place"><a href="${esc(p.url)}" target="_blank">${esc(p.name)} ↗</a><div style="color:#94a3b8;margin-top:2px;">~${Math.round((Number(p.distanceMeters) || 0) / 100) / 10} km away</div></div>`
    ).join('');
    bodyHtml = `<div style="white-space:pre-line;">${esc(syn.answer || 'Session state: ' + sessionState.status)}</div>
      ${syn.localTime ? `<div class="time-strip">🕒 ${esc(syn.city)}, ${esc(syn.state)}: ${esc(syn.localTime)} (${esc(syn.timeZone)})</div>` : ''}
      ${cards ? `<div class="places">${cards}</div>` : ''}`;
  }

  bubble.innerHTML = `<div class="agent-tags">${chips}<a class="link" style="margin-left:auto;" href="${traceUrl}" target="_blank">Temporal Trace ↗</a></div>${bodyHtml}`;
}

async function pollUntilResolved(sessionId, maxAttempts = 30) {
  let latest = null;
  for (let i = 0; i < maxAttempts; i++) {
    await new Promise(r => setTimeout(r, 400));
    const poll = await fetchSession(sessionId);
    if (poll.ok) {
      latest = await poll.json();
      if ((latest.status === 'RESOLVED' && latest.slots?.synthesis?.answer) || latest.status === 'NEEDS_DISAMBIGUATION') {
        break;
      }
    }
  }
  return latest;
}

export async function sendChatMessage(onNavigate) {
  const input = document.getElementById('chat-input');
  const text = input.value.trim();
  if (!text) return;

  input.value = '';
  document.getElementById('episodic-query-input').value = text;
  appendUserBubble(text);

  const btn = document.getElementById('send-btn');
  btn.disabled = true;
  const bubble = appendAgentHtml('<span style="color:#94a3b8;">Dispatching to Temporal &amp; Redis Streams Blackboard...</span>');

  try {
    const res = await fetch(API_BB_QUERY, {
      method: 'POST',
      headers: authHeaders(),
      body: JSON.stringify({ query: text, sessionId: state.activeSessionId || null }),
    });
    if (res.status === 401) {
      logoutUser(onNavigate);
      throw new Error('Keycloak JWT expired (15m TTL) — please sign in again.');
    }

    const rawInit = await res.text();
    const init = rawInit ? JSON.parse(rawInit) : {};
    if (!res.ok) {
      throw new Error(`HTTP ${res.status}: ${init.detail || rawInit || 'Request failed'}`);
    }

    setActiveSessionId(init.sessionId);
    document.getElementById('session-indicator').textContent = `Session: ${state.activeSessionId}`;
    document.getElementById('target-session-id').value = state.activeSessionId;

    const wfId = `geotime-${state.activeSessionId}-v${init.version}`;
    recordTemporalRun({
      wfId,
      sessionId: state.activeSessionId,
      tenant: getActiveTenantLabel(),
      query: text,
      version: init.version,
      status: 'RUNNING',
      ts: new Date().toLocaleTimeString(),
    });

    const polled = await pollUntilResolved(state.activeSessionId, 35);
    const current = polled || init;
    updateLatestTemporalRun(wfId, current.status, current.version);

    const traceUrl = `http://localhost:8233/namespaces/default/workflows/geotime-${esc(state.activeSessionId)}-v${init.version}`;
    if (current.status === 'NEEDS_DISAMBIGUATION') {
      const candidates = current.slots?.disambiguation?.candidates || [];
      const cityLabel = current.slots?.disambiguation?.city || 'this city';
      openDisambigModal(cityLabel, candidates, state.activeSessionId, traceUrl, bubble);
      return;
    }

    renderResolvedBubble(bubble, current, traceUrl);
  } catch (err) {
    bubble.innerHTML = `<span style="color:#fca5a5;">Error: ${esc(err.message)}</span>`;
  } finally {
    btn.disabled = false;
  }
}

export function sendPreset(text, onNavigate) {
  document.getElementById('chat-input').value = text;
  sendChatMessage(onNavigate);
}

export function openDisambigModal(cityLabel, candidates, sid, traceUrl, bubble) {
  _modalCtx = { candidates, sid, traceUrl, bubble };
  document.getElementById('modal-subtitle').innerHTML =
    `Multiple U.S. states match <strong>${esc(cityLabel)}</strong>. Select one to signal the paused Temporal workflow:`;

  const confirmBtn = document.getElementById('modal-confirm-btn');
  confirmBtn.disabled = true;
  confirmBtn.textContent = 'Confirm State & Continue';

  document.getElementById('modal-radio-list').innerHTML = candidates.map((c, idx) => `
    <label style="display:flex;align-items:center;gap:0.6rem;padding:0.55rem 0.75rem;background:var(--bg);border:1px solid var(--border);border-radius:8px;margin-bottom:0.45rem;cursor:pointer;">
      <input type="radio" name="modal-state-radio" value="${idx}" style="width:auto;min-width:auto;" />
      <span><strong>${esc(c.city)}, ${esc(c.state)}</strong> <span style="color:var(--muted);font-size:0.78rem;">(${esc(c.county || 'U.S.')})</span></span>
    </label>`).join('');

  bubble.innerHTML = `<div class="agent-tags"><span class="tag">GeoResolverAgent</span><span class="tag">Temporal HITL Pause</span><a class="link" style="margin-left:auto;" href="${traceUrl}" target="_blank">Temporal Trace ↗</a></div>
    <div style="color:#fbbf24;">⏸ Paused for state disambiguation on <strong>${esc(cityLabel)}</strong>... <button type="button" class="chip-btn js-reopen-modal" style="margin-left:0.5rem;">Re-open Picker</button></div>`;

  document.getElementById('disambig-modal').classList.add('open');
}

export function closeDisambigModal() {
  document.getElementById('disambig-modal').classList.remove('open');
}

export async function submitModalDisambiguation() {
  if (!_modalCtx) return;
  const checked = document.querySelector('input[name="modal-state-radio"]:checked');
  if (!checked) return;

  const chosen = _modalCtx.candidates[Number(checked.value)];
  const { sid, traceUrl, bubble } = _modalCtx;
  const btn = document.getElementById('modal-confirm-btn');
  btn.disabled = true;
  btn.textContent = 'Signaling Temporal...';

  try {
    const res = await fetch(`${API_BB_SESSION}/${encodeURIComponent(sid)}/disambiguate`, {
      method: 'POST',
      headers: authHeaders(),
      body: JSON.stringify(chosen),
    });

    if (res.status === 409) {
      // Workflow already signaled or completed — close modal and sync latest session cleanly
      closeDisambigModal();
      const latestRes = await fetchSession(sid);
      if (latestRes.ok) {
        const latestState = await latestRes.json();
        renderResolvedBubble(bubble, latestState, traceUrl);
      }
      return;
    }

    if (!res.ok) {
      const rawErr = await res.text();
      let detail = rawErr;
      try {
        const parsed = JSON.parse(rawErr);
        detail = parsed.detail || rawErr;
      } catch { /* plain text fallback */ }
      btn.disabled = false;
      btn.textContent = 'Confirm State & Continue';
      bubble.innerHTML = `<span style="color:#fca5a5;">Signal failed (HTTP ${res.status}): ${esc(detail)}</span>`;
      return;
    }

    closeDisambigModal();
    bubble.innerHTML = `<span style="color:#94a3b8;">Resumed Temporal workflow with <strong>${esc(chosen.city)}, ${esc(chosen.state)}</strong>...</span>`;

    const resolvedState = await pollUntilResolved(sid, 30);
    if (resolvedState) {
      renderResolvedBubble(bubble, resolvedState, traceUrl);
    }
  } catch (err) {
    btn.disabled = false;
    btn.textContent = 'Confirm State & Continue';
    bubble.innerHTML = `<span style="color:#fca5a5;">Signal error: ${esc(err.message)}</span>`;
  }
}
