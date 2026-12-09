// Safe DOM rendering for live AG-UI SSE chat, citations, plan progress, handoff badges, and HITL approvals.

export function el(tag, className, textContent) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (textContent !== undefined && textContent !== null) node.textContent = String(textContent);
  return node;
}

export function renderMessages(container, messages) {
  container.replaceChildren();
  if (!messages || messages.length === 0) {
    container.appendChild(el('div', 'msg-card event', 'No messages yet. Send a prompt below to start.'));
    return;
  }
  for (const msg of messages) {
    const role = msg.role || 'assistant';
    const card = el('div', `msg-card ${role}`);
    const roleLabel = role === 'tool' ? `TOOL: ${msg.toolName || msg.toolCallId || ''}` : role.toUpperCase();
    card.appendChild(el('div', 'msg-role', roleLabel));

    if (msg.reasoning) {
      card.appendChild(el('div', 'msg-thinking', msg.reasoning));
    }
    if (msg.content !== undefined && msg.content !== null && String(msg.content).length > 0) {
      card.appendChild(el('div', 'msg-text', typeof msg.content === 'string' ? msg.content : JSON.stringify(msg.content, null, 2)));
    }
    if (Array.isArray(msg.toolCalls)) {
      for (const tc of msg.toolCalls) {
        const fn = tc.function || {};
        card.appendChild(el('pre', 'msg-code', `Call ${fn.name || ''}(${fn.arguments || '{}'})`));
      }
    }
    if (msg.modifiedArguments) {
      card.appendChild(el('div', 'chip chip-warn', `Modified Args: ${msg.modifiedArguments}`));
    }
    if (msg.details && Array.isArray(msg.details.citations) && msg.details.citations.length > 0) {
      const row = el('div', 'citations-row');
      for (const c of msg.details.citations) {
        const cit = el('div', 'citation-card');
        cit.appendChild(el('div', 'session-item-title', c.title || c.id || 'Citation'));
        if (c.sourceUri) cit.appendChild(el('div', 'session-item-meta', c.sourceUri));
        if (c.snippet) cit.appendChild(el('div', 'msg-text', c.snippet));
        row.appendChild(cit);
      }
      card.appendChild(row);
    }
    container.appendChild(card);
  }
  container.scrollTop = container.scrollHeight;
}

export function renderPlanBanner(bannerEl, projectedState) {
  const plan = projectedState && projectedState.plan;
  if (!plan || typeof plan !== 'object') {
    bannerEl.classList.add('hidden');
    bannerEl.replaceChildren();
    return;
  }
  bannerEl.classList.remove('hidden');
  bannerEl.replaceChildren();
  const title = el('div', 'session-item-title', `Plan${plan.goal ? `: ${plan.goal}` : ''}`);
  bannerEl.appendChild(title);
  if (Array.isArray(plan.steps) && plan.steps.length > 0) {
    const stepsWrap = el('div', 'plan-steps');
    for (const s of plan.steps) {
      const st = s.status || 'pending';
      stepsWrap.appendChild(el('span', `plan-step ${st}`, `[${st}] ${s.title || s.id || ''}`));
    }
    bannerEl.appendChild(stepsWrap);
  }
}

export function renderApprovalBanner(bannerEl, pendingApprovals, readOnly, onDecision) {
  if (!pendingApprovals || pendingApprovals.length === 0) {
    bannerEl.classList.add('hidden');
    bannerEl.replaceChildren();
    return;
  }
  const pending = pendingApprovals[0];
  bannerEl.classList.remove('hidden');
  bannerEl.replaceChildren();

  bannerEl.appendChild(el('div', 'session-item-title',
    `HITL Approval Required (${pending.mode}): ${pending.toolName} [${pending.approvalId}]`));
  if (pending.reason) {
    bannerEl.appendChild(el('div', 'session-item-meta', pending.reason));
  }

  const textarea = document.createElement('textarea');
  textarea.className = 'approval-args';
  textarea.rows = 3;
  textarea.value = pending.argumentsJson || '{}';
  textarea.disabled = readOnly;
  bannerEl.appendChild(textarea);

  const actions = el('div', 'approval-actions');
  const approveOnce = el('button', 'btn btn-primary btn-small', 'Approve Once');
  approveOnce.type = 'button';
  approveOnce.disabled = readOnly;
  approveOnce.addEventListener('click', () => {
    const raw = textarea.value.trim();
    const modified = raw && raw !== (pending.argumentsJson || '{}') ? raw : null;
    onDecision(pending, 'APPROVE_ONCE', modified);
  });

  const approveSession = el('button', 'btn btn-secondary btn-small', 'Approve Session');
  approveSession.type = 'button';
  approveSession.disabled = readOnly;
  approveSession.addEventListener('click', () => onDecision(pending, 'APPROVE_SESSION', null));

  const rejectBtn = el('button', 'btn btn-danger btn-small', 'Reject');
  rejectBtn.type = 'button';
  rejectBtn.disabled = readOnly;
  rejectBtn.addEventListener('click', () => onDecision(pending, 'REJECT', null));

  actions.appendChild(approveOnce);
  actions.appendChild(approveSession);
  actions.appendChild(rejectBtn);
  bannerEl.appendChild(actions);
}
