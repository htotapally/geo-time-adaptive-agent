import { state } from './api.js';
import { syncAuthUi, loginKeycloak, quickLogin, logoutUser } from './auth.js';
import {
  startNewChat,
  sendChatMessage,
  sendPreset,
  closeDisambigModal,
  submitModalDisambiguation,
} from './chat.js';
import {
  refreshSessionHistory,
  renderTemporalTable,
  recallMilvusEpisodes,
  probeSessionRead,
  attemptWritePoisoning,
} from './history.js';

import { runKvCacheBenchmark } from './kvcache.js';

export function switchTab(name) {
  document.querySelectorAll('.tab-btn').forEach(b => b.classList.toggle('active', b.dataset.tab === name));
  document.querySelectorAll('.tab-pane').forEach(p => p.classList.toggle('active', p.id === `tab-${name}`));
  if (name === 'session' && state.activeSessionId) refreshSessionHistory();
  if (name === 'temporal') renderTemporalTable();
  if (name === 'episodic' && state.accessToken) recallMilvusEpisodes();
}

function bindEvents() {
  document.querySelectorAll('.tab-btn[data-tab]').forEach(btn => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });
  document.getElementById('logout-tab-btn')?.addEventListener('click', () => logoutUser(switchTab));

  document.getElementById('login-btn')?.addEventListener('click', () => loginKeycloak(switchTab));
  document.getElementById('login-password')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') loginKeycloak(switchTab);
  });
  document.querySelectorAll('.js-quick-login').forEach(btn => {
    btn.addEventListener('click', () => quickLogin(btn.dataset.user, btn.dataset.pass, switchTab));
  });

  document.getElementById('new-chat-btn')?.addEventListener('click', startNewChat);
  document.getElementById('send-btn')?.addEventListener('click', () => sendChatMessage(switchTab));
  document.getElementById('chat-input')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      sendChatMessage(switchTab);
    }
  });
  document.querySelectorAll('.js-preset').forEach(btn => {
    btn.addEventListener('click', () => sendPreset(btn.dataset.prompt, switchTab));
  });

  document.getElementById('refresh-session-btn')?.addEventListener('click', refreshSessionHistory);

  document.getElementById('query-milvus-btn')?.addEventListener('click', recallMilvusEpisodes);
  document.getElementById('search-episodes-btn')?.addEventListener('click', recallMilvusEpisodes);
  document.getElementById('episodic-query-input')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') recallMilvusEpisodes();
  });

  document.getElementById('probe-read-btn')?.addEventListener('click', probeSessionRead);
  document.getElementById('attempt-poison-btn')?.addEventListener('click', attemptWritePoisoning);

  document.querySelectorAll('.js-close-modal').forEach(btn => {
    btn.addEventListener('click', closeDisambigModal);
  });
  document.getElementById('modal-confirm-btn')?.addEventListener('click', submitModalDisambiguation);
  document.getElementById('disambig-modal')?.addEventListener('click', (e) => {
    if (e.target.id === 'disambig-modal') closeDisambigModal();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') closeDisambigModal();
  });

  document.addEventListener('change', (e) => {
    if (e.target?.name === 'modal-state-radio') {
      document.getElementById('modal-confirm-btn').disabled = false;
    }
  });
  document.addEventListener('click', (e) => {
    if (e.target?.closest('.js-reopen-modal')) {
      document.getElementById('disambig-modal').classList.add('open');
    }
  });
  
  document.getElementById('run-kv-bench-btn')?.addEventListener('click', runKvCacheBenchmark);  
}

function init() {
  bindEvents();
  if (state.activeSessionId) {
    document.getElementById('session-indicator').textContent = `Session: ${state.activeSessionId}`;
    document.getElementById('target-session-id').value = state.activeSessionId;
  }
  syncAuthUi(Boolean(state.accessToken), switchTab);
}

init();
