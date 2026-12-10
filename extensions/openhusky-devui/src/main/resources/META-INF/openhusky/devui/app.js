import {
  abortRun,
  compactSession,
  createSession,
  deleteSession,
  downloadExport,
  fetchMeta,
  fetchSessionDetail,
  fetchSessions,
  forkSession,
  readSsePost,
  rewindSession,
  steerRun,
  submitApproval
} from './api.js';
import { el, renderApprovalBanner, renderMessages, renderPlanBanner } from './chat.js';
import { renderInspector } from './inspector.js';

const state = {
  meta: null,
  selectedAgent: null,
  sessions: [],
  selectedSessionId: null,
  sessionDetail: null,
  activeTab: 'waterfall',
  streaming: false,
  streamAbort: null
};

const dom = {
  versionBadge: document.getElementById('versionBadge'),
  readOnlyBadge: document.getElementById('readOnlyBadge'),
  agentSelect: document.getElementById('agentSelect'),
  agentMetaChips: document.getElementById('agentMetaChips'),
  newSessionBtn: document.getElementById('newSessionBtn'),
  exportEvalSetBtn: document.getElementById('exportEvalSetBtn'),
  exportCassetteBtn: document.getElementById('exportCassetteBtn'),
  sessionSearch: document.getElementById('sessionSearch'),
  refreshSessionsBtn: document.getElementById('refreshSessionsBtn'),
  sessionList: document.getElementById('sessionList'),
  activeSessionTitle: document.getElementById('activeSessionTitle'),
  activeProfileBadge: document.getElementById('activeProfileBadge'),
  compactBtn: document.getElementById('compactBtn'),
  refreshDetailBtn: document.getElementById('refreshDetailBtn'),
  planBanner: document.getElementById('planBanner'),
  approvalBanner: document.getElementById('approvalBanner'),
  chatMessages: document.getElementById('chatMessages'),
  chatForm: document.getElementById('chatForm'),
  promptInput: document.getElementById('promptInput'),
  sendBtn: document.getElementById('sendBtn'),
  steerBtn: document.getElementById('steerBtn'),
  abortBtn: document.getElementById('abortBtn'),
  inspectorBody: document.getElementById('inspectorBody'),
  toast: document.getElementById('toast')
};

function showToast(msg) {
  dom.toast.textContent = msg;
  dom.toast.classList.remove('hidden');
  clearTimeout(showToast._timer);
  showToast._timer = setTimeout(() => dom.toast.classList.add('hidden'), 3200);
}

function currentAgentInfo() {
  if (!state.meta || !state.meta.agents) return null;
  return state.meta.agents.find(a => a.name === state.selectedAgent) || state.meta.agents[0] || null;
}

function updateControls() {
  const ro = Boolean(state.meta && state.meta.readOnly);
  const hasSession = Boolean(state.selectedSessionId);
  const evalAvail = Boolean(state.meta && state.meta.capabilities && state.meta.capabilities.evalExport);

  dom.readOnlyBadge.classList.toggle('hidden', !ro);
  dom.newSessionBtn.disabled = ro;
  dom.sendBtn.disabled = ro || state.streaming;
  dom.promptInput.disabled = ro;
  dom.compactBtn.disabled = ro || !hasSession;
  dom.refreshDetailBtn.disabled = !hasSession;
  dom.exportEvalSetBtn.disabled = !hasSession || !evalAvail;
  dom.exportCassetteBtn.disabled = !hasSession || !evalAvail;
  dom.steerBtn.classList.toggle('hidden', !state.streaming || ro);
  dom.abortBtn.classList.toggle('hidden', !state.streaming || ro);

  const info = currentAgentInfo();
  dom.agentMetaChips.replaceChildren();
  if (info) {
    if (info.modelId) dom.agentMetaChips.appendChild(el('span', 'chip', info.modelId));
    dom.agentMetaChips.appendChild(el('span', 'chip', info.approvalMode));
  }
}

function renderSessionList() {
  dom.sessionList.replaceChildren();
  const ro = Boolean(state.meta && state.meta.readOnly);
  for (const s of state.sessions) {
    const item = el('div', `session-item${s.sessionId === state.selectedSessionId ? ' active' : ''}`);
    item.setAttribute('role', 'listitem');
    const left = el('div');
    left.appendChild(el('div', 'session-item-title', s.title || s.sessionId));
    left.appendChild(el('div', 'session-item-meta', `${s.sessionId} · ${s.entryCount || 0} entries`));
    item.appendChild(left);
    item.addEventListener('click', () => selectSession(s.sessionId));

    if (!ro) {
      const del = el('button', 'btn btn-small btn-danger', '×');
      del.type = 'button';
      del.title = 'Delete session';
      del.addEventListener('click', async (ev) => {
        ev.stopPropagation();
        try {
          await deleteSession(state.selectedAgent, s.sessionId);
          if (state.selectedSessionId === s.sessionId) {
            state.selectedSessionId = null;
            state.sessionDetail = null;
          }
          await refreshSessions();
          renderDetail();
        } catch (err) {
          showToast(err.message);
        }
      });
      item.appendChild(del);
    }
    dom.sessionList.appendChild(item);
  }
}

function renderDetail() {
  const detail = state.sessionDetail;
  const ro = Boolean(state.meta && state.meta.readOnly);
  if (!detail) {
    dom.activeSessionTitle.textContent = state.selectedSessionId || 'Select or start a session';
    dom.activeProfileBadge.classList.add('hidden');
    renderPlanBanner(dom.planBanner, null);
    renderApprovalBanner(dom.approvalBanner, [], ro, handleApprovalDecision);
    renderMessages(dom.chatMessages, []);
    renderInspector(dom.inspectorBody, state.activeTab, null, currentAgentInfo(), ro, inspectorHandlers());
    updateControls();
    return;
  }

  dom.activeSessionTitle.textContent = `${detail.title || detail.sessionId} (${detail.sessionId})`;
  if (detail.activeProfileId) {
    dom.activeProfileBadge.textContent = `Profile: ${detail.activeProfileId}`;
    dom.activeProfileBadge.classList.remove('hidden');
  } else {
    dom.activeProfileBadge.classList.add('hidden');
  }

  renderPlanBanner(dom.planBanner, detail.projectedState);
  renderApprovalBanner(dom.approvalBanner, detail.pendingApprovals || [], ro, handleApprovalDecision);
  renderMessages(dom.chatMessages, detail.messages || []);
  renderInspector(dom.inspectorBody, state.activeTab, detail, currentAgentInfo(), ro, inspectorHandlers());
  updateControls();
}

function inspectorHandlers() {
  return {
    onRewind: async (entryId) => {
      if (!state.selectedSessionId) return;
      try {
        await rewindSession(state.selectedAgent, state.selectedSessionId, entryId);
        await loadSessionDetail(state.selectedSessionId);
        showToast('Rewound branch to ' + entryId);
      } catch (err) {
        showToast(err.message);
      }
    },
    onFork: async (entryId) => {
      if (!state.selectedSessionId) return;
      try {
        const forked = await forkSession(state.selectedAgent, state.selectedSessionId, entryId);
        await refreshSessions();
        await selectSession(forked.sessionId);
        showToast('Forked new session ' + forked.sessionId);
      } catch (err) {
        showToast(err.message);
      }
    }
  };
}

async function handleApprovalDecision(pending, decision, modifiedArgumentsJson) {
  try {
    const payload = { approvalId: pending.approvalId, threadId: state.selectedSessionId, decision };
    if (modifiedArgumentsJson) payload.modifiedArgumentsJson = modifiedArgumentsJson;
    await submitApproval(state.selectedAgent, state.selectedSessionId, pending.approvalId, payload, () => {});
    await loadSessionDetail(state.selectedSessionId);
    showToast(`Approval ${pending.approvalId}: ${decision}`);
  } catch (err) {
    showToast(err.message);
  }
}

async function refreshSessions() {
  if (!state.selectedAgent) return;
  try {
    state.sessions = await fetchSessions(state.selectedAgent, dom.sessionSearch.value);
    renderSessionList();
  } catch (err) {
    showToast(err.message);
  }
}

async function loadSessionDetail(sessionId) {
  if (!state.selectedAgent || !sessionId) return;
  try {
    state.sessionDetail = await fetchSessionDetail(state.selectedAgent, sessionId);
    renderDetail();
  } catch (err) {
    showToast(err.message);
  }
}

async function selectSession(sessionId) {
  state.selectedSessionId = sessionId;
  renderSessionList();
  await loadSessionDetail(sessionId);
}

async function handleSendPrompt(ev) {
  ev.preventDefault();
  const text = dom.promptInput.value.trim();
  if (!text || state.streaming) return;
  if (!state.selectedSessionId) {
    const created = await createSession(state.selectedAgent, text.slice(0, 48));
    state.selectedSessionId = created.sessionId;
    await refreshSessions();
  }
  dom.promptInput.value = '';
  state.streaming = true;
  state.streamAbort = new AbortController();
  updateControls();

  const streamingCard = el('div', 'msg-card assistant');
  streamingCard.appendChild(el('div', 'msg-role', 'ASSISTANT (STREAMING)'));
  const textNode = el('div', 'msg-text', '');
  streamingCard.appendChild(textNode);
  dom.chatMessages.appendChild(streamingCard);
  dom.chatMessages.scrollTop = dom.chatMessages.scrollHeight;

  try {
    await readSsePost(
      `./api/agents/${encodeURIComponent(state.selectedAgent)}/agui/run`,
      {
        threadId: state.selectedSessionId,
        messages: [{ role: 'user', content: text }]
      },
      (event) => {
        if (event.type === 'TEXT_MESSAGE_CONTENT' && event.delta) {
          textNode.textContent += event.delta;
          dom.chatMessages.scrollTop = dom.chatMessages.scrollHeight;
        } else if (event.type === 'CUSTOM' && event.name === 'openhusky:approval_requested') {
          loadSessionDetail(state.selectedSessionId);
        } else if (event.type === 'RUN_ERROR') {
          showToast(event.message || 'Run error');
        }
      },
      state.streamAbort.signal
    );
  } catch (err) {
    if (err.name !== 'AbortError') showToast(err.message);
  } finally {
    state.streaming = false;
    state.streamAbort = null;
    await refreshSessions();
    await loadSessionDetail(state.selectedSessionId);
  }
}

async function bootstrap() {
  try {
    state.meta = await fetchMeta();
    dom.versionBadge.textContent = `v${state.meta.version || '0.7.0'}`;
    dom.agentSelect.replaceChildren();
    for (const a of state.meta.agents || []) {
      const opt = document.createElement('option');
      opt.value = a.name;
      opt.textContent = a.name;
      dom.agentSelect.appendChild(opt);
    }
    state.selectedAgent = state.meta.defaultAgent || (state.meta.agents[0] && state.meta.agents[0].name);
    dom.agentSelect.value = state.selectedAgent;
    updateControls();
    await refreshSessions();
    if (state.sessions.length > 0) {
      await selectSession(state.sessions[0].sessionId);
    } else {
      renderDetail();
    }
  } catch (err) {
    showToast('Failed to load DevUI metadata: ' + err.message);
  }
}

dom.agentSelect.addEventListener('change', async () => {
  state.selectedAgent = dom.agentSelect.value;
  state.selectedSessionId = null;
  state.sessionDetail = null;
  await refreshSessions();
  renderDetail();
});

dom.newSessionBtn.addEventListener('click', async () => {
  try {
    const created = await createSession(state.selectedAgent, '');
    await refreshSessions();
    await selectSession(created.sessionId);
  } catch (err) {
    showToast(err.message);
  }
});

dom.refreshSessionsBtn.addEventListener('click', refreshSessions);
dom.sessionSearch.addEventListener('input', refreshSessions);
dom.refreshDetailBtn.addEventListener('click', () => loadSessionDetail(state.selectedSessionId));
dom.compactBtn.addEventListener('click', async () => {
  if (!state.selectedSessionId) return;
  try {
    const res = await compactSession(state.selectedAgent, state.selectedSessionId);
    await loadSessionDetail(state.selectedSessionId);
    showToast(res.compacted ? 'Context compacted' : 'Nothing to compact');
  } catch (err) {
    showToast(err.message);
  }
});
dom.exportEvalSetBtn.addEventListener('click', () =>
  downloadExport(state.selectedAgent, state.selectedSessionId, 'evalset').catch(e => showToast(e.message)));
dom.exportCassetteBtn.addEventListener('click', () =>
  downloadExport(state.selectedAgent, state.selectedSessionId, 'cassette').catch(e => showToast(e.message)));

dom.chatForm.addEventListener('submit', handleSendPrompt);
dom.promptInput.addEventListener('keydown', (ev) => {
  if (ev.key === 'Enter' && !ev.shiftKey) {
    ev.preventDefault();
    dom.chatForm.requestSubmit();
  }
});
dom.steerBtn.addEventListener('click', async () => {
  const txt = dom.promptInput.value.trim();
  if (!txt || !state.selectedSessionId) return;
  dom.promptInput.value = '';
  try {
    await steerRun(state.selectedAgent, state.selectedSessionId, txt);
    showToast('Steer sent');
  } catch (err) {
    showToast(err.message);
  }
});
dom.abortBtn.addEventListener('click', async () => {
  if (!state.selectedSessionId) return;
  try {
    await abortRun(state.selectedAgent, state.selectedSessionId);
    if (state.streamAbort) state.streamAbort.abort();
    showToast('Abort sent');
  } catch (err) {
    showToast(err.message);
  }
});

for (const tabBtn of document.querySelectorAll('.tab-btn')) {
  tabBtn.addEventListener('click', () => {
    for (const b of document.querySelectorAll('.tab-btn')) b.classList.remove('active');
    tabBtn.classList.add('active');
    state.activeTab = tabBtn.getAttribute('data-tab') || 'waterfall';
    renderInspector(
      dom.inspectorBody,
      state.activeTab,
      state.sessionDetail,
      currentAgentInfo(),
      Boolean(state.meta && state.meta.readOnly),
      inspectorHandlers()
    );
  });
}

bootstrap();
