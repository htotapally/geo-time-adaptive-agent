import { state } from './api.js';

let activeSpeaker = 'alice';
let streamAbortController = null;

function headers(json = false) {
  const h = {};
  if (state.accessToken) {
    h['Authorization'] = `Bearer ${state.accessToken}`;
  }
  if (json) {
    h['Content-Type'] = 'application/json';
  }
  return h;
}

function getChannelId() {
  const val = document.getElementById('ch-id-input')?.value?.trim();
  return val || 'city-ops';
}

function setSseBadge(text, ok) {
  const el = document.getElementById('ch-sse-status');
  if (!el) return;
  el.textContent = text;
  el.style.background = ok ? 'rgba(34,197,94,0.18)' : 'rgba(239,68,68,0.18)';
  el.style.color = ok ? '#4ade80' : '#f87171';
}

function renderMessageEvent(evt) {
  const feed = document.getElementById('ch-feed');
  if (!feed) return;
  if (feed.querySelector('p')) feed.innerHTML = '';

  const accepted = evt.filterDecision?.accepted;
  const reason = evt.filterDecision?.reason || 'UNKNOWN';
  const micros = evt.filterDecision?.latencyMicros ?? 0;
  const msText = (micros / 1000).toFixed(2) + 'ms';

  const badgeBg = accepted ? 'rgba(34,197,94,0.18)' : 'rgba(245,158,11,0.2)';
  const badgeColor = accepted ? '#4ade80' : '#fbbf24';
  const badgeLabel = accepted
    ? `ACCEPTED • ${msText}`
    : `DROPPED: ${reason} • ${msText}`;

  const row = document.createElement('div');
  row.style.cssText =
    'padding:0.5rem 0.65rem;border-radius:6px;background:rgba(30,41,59,0.85);border:1px solid rgba(148,163,184,0.14);';
  row.innerHTML = `
    <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:0.25rem;gap:0.4rem;">
      <strong style="font-size:0.78rem;color:#93c5fd;">@${escapeHtml(evt.speakerId || 'anon')}</strong>
      <span style="font-size:0.68rem;padding:0.12rem 0.45rem;border-radius:999px;background:${badgeBg};color:${badgeColor};font-family:monospace;">
        ${escapeHtml(badgeLabel)}
      </span>
    </div>
    <div style="font-size:0.84rem;color:#f1f5f9;">${escapeHtml(evt.text || '')}</div>
  `;
  feed.appendChild(row);
  feed.scrollTop = feed.scrollHeight;

  if (evt.storeWrites) {
    renderWriteTelemetry(evt.storeWrites);
  }
}

function renderWriteTelemetry(writes) {
  document.getElementById('ch-total-latency').textContent = 'Last write fan-out';
  updateWriteCol('solr', writes.solr);
  updateWriteCol('vector', writes.vector);
  updateWriteCol('graphiti', writes.graphiti);
}

function updateWriteCol(key, info) {
  const msEl = document.getElementById(`insp-${key}-ms`);
  const bodyEl = document.getElementById(`insp-${key}-body`);
  if (!msEl || !bodyEl || !info) return;

  msEl.textContent = `${info.latencyMs}ms`;
  msEl.style.color = info.written ? '#4ade80' : '#fbbf24';
  bodyEl.style.color = '#e2e8f0';
  bodyEl.textContent = JSON.stringify(
    { status: info.status, written: info.written, payload: info.payload },
    null,
    2
  );
}

function renderQueryResult(res) {
  document.getElementById('ch-total-latency').textContent = `Parallel read: ${res.totalLatencyMs}ms`;
  updateReadCol('solr', res.solr);
  updateReadCol('vector', res.vector);
  updateReadCol('graphiti', res.graphiti);
}

function updateReadCol(key, telemetry) {
  const msEl = document.getElementById(`insp-${key}-ms`);
  const bodyEl = document.getElementById(`insp-${key}-body`);
  if (!msEl || !bodyEl || !telemetry) return;

  msEl.textContent = `${telemetry.latencyMs}ms (${telemetry.hitCount})`;
  msEl.style.color = '#38bdf8';
  bodyEl.style.color = '#e2e8f0';

  if (!telemetry.hits || telemetry.hits.length === 0) {
    bodyEl.textContent = '0 hits';
    return;
  }
  bodyEl.textContent = telemetry.hits
    .map((h, idx) => `#${idx + 1} [${Number(h.score).toFixed(3)}]\n${h.content}`)
    .join('\n\n---\n\n');
}

async function connectSseStream() {
  if (streamAbortController) {
    streamAbortController.abort();
  }
  streamAbortController = new AbortController();
  const channelId = encodeURIComponent(getChannelId());

  // Load recent history first
  try {
    const histRes = await fetch(`/api/channels/${channelId}/history`, {
      headers: headers(false),
    });
    if (histRes.ok) {
      const items = await histRes.json();
      const feed = document.getElementById('ch-feed');
      if (feed && items.length > 0) {
        feed.innerHTML = '';
        items.forEach(renderMessageEvent);
      }
    }
  } catch (_) {}

  setSseBadge('Connecting...', false);
  try {
    const resp = await fetch(`/api/channels/${channelId}/stream`, {
      headers: headers(false),
      signal: streamAbortController.signal,
    });
    if (!resp.ok || !resp.body) {
      setSseBadge(`Auth/HTTP ${resp.status}`, false);
      return;
    }
    setSseBadge(`Live: #${getChannelId()}`, true);

    const reader = resp.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let currentEvent = 'message';

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split('\n');
      buffer = lines.pop() || '';

      for (const rawLine of lines) {
        const line = rawLine.trimEnd();
        if (line.startsWith('event:')) {
          currentEvent = line.slice(6).trim();
        } else if (line.startsWith('data:')) {
          const jsonStr = line.slice(5).trim();
          if (currentEvent === 'message' && jsonStr) {
            try {
              renderMessageEvent(JSON.parse(jsonStr));
            } catch (_) {}
          }
          currentEvent = 'message';
        }
      }
    }
  } catch (err) {
    if (err.name !== 'AbortError') {
      setSseBadge('Stream closed', false);
    }
  }
}

async function sendChannelMessage(overrideText) {
  const input = document.getElementById('ch-msg-input');
  const text = (overrideText ?? input?.value ?? '').trim();
  if (!text) return;
  if (!overrideText && input) input.value = '';

  const channelId = encodeURIComponent(getChannelId());
  const resp = await fetch(`/api/channels/${channelId}/messages`, {
    method: 'POST',
    headers: headers(true),
    body: JSON.stringify({ speakerId: activeSpeaker, text }),
  });

  if (!resp.ok) {
    alert(`Failed to post message (HTTP ${resp.status}). Make sure you are signed in on Tab 1.`);
    return;
  }
  // If SSE is not yet connected, still render the returned event immediately
  if (!streamAbortController) {
    const evt = await resp.json();
    renderMessageEvent(evt);
  }
}

async function queryAllStores() {
  const q = document.getElementById('ch-query-input')?.value?.trim();
  if (!q) return;
  const channelId = encodeURIComponent(getChannelId());
  const resp = await fetch(
    `/api/channels/${channelId}/query?q=${encodeURIComponent(q)}&limit=5`,
    { headers: headers(false) }
  );
  if (!resp.ok) {
    alert(`Query failed (HTTP ${resp.status}). Sign in first.`);
    return;
  }
  const data = await resp.json();
  renderQueryResult(data);
}

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

document.addEventListener('DOMContentLoaded', () => {
  document.getElementById('ch-connect-btn')?.addEventListener('click', connectSseStream);
  document.getElementById('ch-send-btn')?.addEventListener('click', () => sendChannelMessage());
  document.getElementById('ch-msg-input')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') sendChannelMessage();
  });
  document.getElementById('ch-query-btn')?.addEventListener('click', queryAllStores);
  document.getElementById('ch-query-input')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') queryAllStores();
  });

  document.querySelectorAll('.ch-speaker-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      activeSpeaker = btn.dataset.speaker || 'alice';
      document.querySelectorAll('.ch-speaker-btn').forEach((b) => {
        b.classList.toggle('btn-ghost', b !== btn);
      });
    });
  });

  document.querySelectorAll('.ch-chip').forEach((chip) => {
    chip.addEventListener('click', () => {
      sendChannelMessage(chip.dataset.text || '');
    });
  });
});
