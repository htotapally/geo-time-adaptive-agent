import { authHeaders, esc } from './api.js';

export async function runKvCacheBenchmark() {
  const input = document.getElementById('kv-query-input');
  const btn = document.getElementById('run-kv-bench-btn');
  const box = document.getElementById('kv-results-container');
  const query = input.value.trim();
  if (!query) return;

  btn.disabled = true;
  btn.textContent = 'Running 4-call Bifrost Probe...';
  box.innerHTML = '<p style="color:var(--muted);font-size:0.85rem;">Warming prefix caches (Turn 1) and measuring Turn 2 prefill reuse...</p>';

  try {
    const res = await fetch('/api/kv-cache/compare', {
      method: 'POST',
      headers: authHeaders(),
      body: JSON.stringify({ query }),
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || `HTTP ${res.status}`);

    const hit = data.cacheHit.measured;
    const bust = data.cacheBust.measured;
    const savedMs = Math.max(0, bust.totalLatencyMs - hit.totalLatencyMs);

    box.innerHTML = `
      <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(320px,1fr));gap:0.85rem;">
        <div style="background:var(--bg);border:1px solid #10b98166;border-radius:10px;padding:1rem;">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:0.5rem;">
            <strong style="color:#34d399;">Cache Hit (Static-First Prefix)</strong>
            <span class="badge-ok">${esc(hit.cacheHitPercent)}% Cached</span>
          </div>
          <code style="display:block;font-size:0.74rem;color:var(--muted);margin-bottom:0.65rem;word-break:break-all;">${esc(data.cacheHit.prefixPreview)}</code>
          <table class="data-table">
            <tbody>
              <tr><td>Prompt Tokens</td><td><strong>${esc(hit.promptTokens)}</strong></td></tr>
              <tr><td>Cached Tokens</td><td><strong style="color:#34d399;">${esc(hit.cachedTokens)}</strong></td></tr>
              <tr><td>Turn 2 Latency</td><td><strong>${esc(hit.totalLatencyMs)} ms</strong> ${savedMs > 0 ? `<span class="badge-ok">-${savedMs} ms faster</span>` : ''}</td></tr>
            </tbody>
          </table>
        </div>

        <div style="background:var(--bg);border:1px solid #ef444466;border-radius:10px;padding:1rem;">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:0.5rem;">
            <strong style="color:#fca5a5;">Cache Bust (Volatile-Head Prefix)</strong>
            <span class="badge-block">${esc(bust.cacheHitPercent)}% Cached</span>
          </div>
          <code style="display:block;font-size:0.74rem;color:var(--muted);margin-bottom:0.65rem;word-break:break-all;">${esc(data.cacheBust.prefixPreview)}</code>
          <table class="data-table">
            <tbody>
              <tr><td>Prompt Tokens</td><td><strong>${esc(bust.promptTokens)}</strong></td></tr>
              <tr><td>Cached Tokens</td><td><strong style="color:#fca5a5;">${esc(bust.cachedTokens)}</strong></td></tr>
              <tr><td>Turn 2 Latency</td><td><strong>${esc(bust.totalLatencyMs)} ms</strong></td></tr>
            </tbody>
          </table>
        </div>
      </div>`;
  } catch (err) {
    box.innerHTML = `<p style="color:#fca5a5;font-size:0.85rem;">Benchmark failed: ${esc(err.message)}</p>`;
  } finally {
    btn.disabled = false;
    btn.textContent = 'Run Side-by-Side Probe';
  }
}
