// Right-pane business-agent inspector views: Waterfall Gantt, State Diff, Context & Branch Tree, Handoffs & Tools.
import { el } from './chat.js';

export function renderInspector(container, activeTab, detail, agentInfo, readOnly, handlers) {
  container.replaceChildren();
  if (!detail && activeTab !== 'handoffs') {
    container.appendChild(el('div', 'session-item-meta', 'Select a session to inspect traces, state diffs, and branches.'));
    return;
  }
  if (activeTab === 'waterfall') {
    renderWaterfall(container, detail.traceWaterfall || []);
  } else if (activeTab === 'state') {
    renderStateDiff(container, detail.stateHistory || [], detail.projectedState || {});
  } else if (activeTab === 'context') {
    renderContextAndTree(container, detail.contextInspector, detail.branchTree || [], readOnly, handlers);
  } else if (activeTab === 'handoffs') {
    renderHandoffsAndTools(container, detail ? (detail.handoffTimeline || []) : [], agentInfo);
  }
}

function renderWaterfall(container, spans) {
  if (!spans.length) {
    container.appendChild(el('div', 'session-item-meta', 'No trace spans recorded on active branch.'));
    return;
  }
  const maxEnd = Math.max(1, ...spans.map(s => s.endOffsetMs || 0));
  for (const s of spans) {
    const row = el('div', 'span-row');
    const head = el('div', 'span-head');
    head.appendChild(el('span', '', s.label || s.kind));
    head.appendChild(el('span', 'chip', `${s.durationMs || 0} ms`));
    row.appendChild(head);

    const track = el('div', 'span-bar-track');
    const leftPct = Math.min(99, ((s.startOffsetMs || 0) / maxEnd) * 100);
    const widthPct = Math.max(1.5, (((s.endOffsetMs || 0) - (s.startOffsetMs || 0)) / maxEnd) * 100);
    const fill = el('div', 'span-bar-fill');
    fill.style.left = `${leftPct}%`;
    fill.style.width = `${Math.min(100 - leftPct, widthPct)}%`;
    track.appendChild(fill);

    if (s.kind === 'llm_step' && s.ttftMs > 0 && s.durationMs > 0) {
      const ttft = el('div', 'span-bar-ttft');
      ttft.style.left = `${leftPct}%`;
      ttft.style.width = `${Math.min(widthPct, (s.ttftMs / s.durationMs) * widthPct)}%`;
      track.appendChild(ttft);
    }
    row.appendChild(track);

    const meta = el('div', 'span-meta');
    meta.appendChild(el('span', '', `kind=${s.kind}`));
    if (s.modelId) meta.appendChild(el('span', '', `model=${s.modelId}`));
    if (s.profileId) meta.appendChild(el('span', '', `profile=${s.profileId}`));
    if (s.ttftMs !== undefined && s.ttftMs !== null) meta.appendChild(el('span', '', `ttft=${s.ttftMs}ms`));
    if (s.generationMs !== undefined && s.generationMs !== null) meta.appendChild(el('span', '', `gen=${s.generationMs}ms`));
    if (s.usage) meta.appendChild(el('span', '', `tokens=${s.usage.totalTokens || 0}`));
    if (s.approvalModified) meta.appendChild(el('span', 'chip chip-warn', 'args-modified'));
    if (s.citationsCount > 0) meta.appendChild(el('span', 'chip chip-good', `${s.citationsCount} citation(s)`));
    if (s.isError) meta.appendChild(el('span', 'chip chip-bad', 'error'));
    row.appendChild(meta);
    container.appendChild(row);
  }
}

function renderStateDiff(container, history, projectedState) {
  const projHeader = el('div', 'session-item-title', 'Projected State');
  container.appendChild(projHeader);
  container.appendChild(el('pre', 'msg-code', JSON.stringify(projectedState, null, 2)));

  const diffHeader = el('div', 'session-item-title', `StatePatch History (${history.length})`);
  diffHeader.style.marginTop = '12px';
  container.appendChild(diffHeader);

  for (const patch of history) {
    const card = el('div', 'diff-card');
    card.appendChild(el('div', 'span-head', `${patch.namespace} @ ${patch.entryId}`));
    for (const d of patch.diffs || []) {
      const line = el('div', 'msg-text');
      line.appendChild(el('span', `diff-op-${d.op}`, `[${d.op}] `));
      line.appendChild(document.createTextNode(`${d.key}: ${JSON.stringify(d.oldValue)} -> ${JSON.stringify(d.newValue)}`));
      card.appendChild(line);
    }
    container.appendChild(card);
  }
}

function renderContextAndTree(container, ctx, tree, readOnly, handlers) {
  if (ctx) {
    const ratio = ctx.modelContextWindow > 0 ? Math.min(100, Math.round((ctx.contextTokensEstimate / ctx.modelContextWindow) * 100)) : 0;
    container.appendChild(el('div', 'session-item-title',
      `Context Estimate: ${ctx.contextTokensEstimate} / ${ctx.modelContextWindow || '?'} tokens (${ratio}%)`));
    const meter = el('div', 'context-meter');
    const fill = el('div', 'context-meter-fill');
    fill.style.width = `${ratio}%`;
    meter.appendChild(fill);
    container.appendChild(meter);
    container.appendChild(el('div', 'session-item-meta',
      `Active Window: ${ctx.activeWindowCount} entries | Archived: ${ctx.archivedCount} entries | Compactions: ${(ctx.compactions || []).length}`));
  }

  const treeHeader = el('div', 'session-item-title', `Branch Tree (${tree.length} nodes)`);
  treeHeader.style.margin = '12px 0 6px';
  container.appendChild(treeHeader);

  for (const node of tree) {
    const item = el('div', `tree-node${node.onActiveBranch ? ' active-branch' : ''}`);
    const head = el('div', 'span-head');
    head.appendChild(el('span', '', `${node.entryType}${node.isLeaf ? ' (LEAF)' : ''}`));
    head.appendChild(el('span', 'session-item-meta', node.id));
    item.appendChild(head);
    item.appendChild(el('div', 'session-item-meta', node.label || ''));

    const actions = el('div', 'approval-actions');
    actions.style.marginTop = '6px';
    const rewindBtn = el('button', 'btn btn-small btn-secondary', 'Rewind Here');
    rewindBtn.type = 'button';
    rewindBtn.disabled = readOnly || node.isLeaf;
    rewindBtn.addEventListener('click', () => handlers.onRewind(node.id));

    const forkBtn = el('button', 'btn btn-small btn-secondary', 'Fork Here');
    forkBtn.type = 'button';
    forkBtn.disabled = readOnly;
    forkBtn.addEventListener('click', () => handlers.onFork(node.id));

    actions.appendChild(rewindBtn);
    actions.appendChild(forkBtn);
    item.appendChild(actions);
    container.appendChild(item);
  }
}

function renderHandoffsAndTools(container, handoffs, agentInfo) {
  container.appendChild(el('div', 'session-item-title', `Handoff Timeline (${handoffs.length})`));
  if (!handoffs.length) {
    container.appendChild(el('div', 'session-item-meta', 'No AgentProfile handoffs recorded on active branch.'));
  } else {
    for (const h of handoffs) {
      const card = el('div', 'diff-card');
      card.appendChild(el('div', 'span-head', `${h.previousProfileId || 'root'} -> ${h.profileId || 'root'}`));
      card.appendChild(el('div', 'session-item-meta', `${h.reason || ''} (sticky=${h.sticky})`));
      container.appendChild(card);
    }
  }

  if (agentInfo) {
    const profHeader = el('div', 'session-item-title', `Configured Profiles (${(agentInfo.profiles || []).length})`);
    profHeader.style.marginTop = '12px';
    container.appendChild(profHeader);
    for (const p of agentInfo.profiles || []) {
      const card = el('div', 'diff-card');
      card.appendChild(el('div', 'span-head', `${p.displayName || p.id} (${p.id})`));
      card.appendChild(el('div', 'session-item-meta', `${p.description || ''} | targets=${(p.handoffTargets || []).join(', ')}`));
      container.appendChild(card);
    }

    const toolHeader = el('div', 'session-item-title', `Configured Tools (${(agentInfo.tools || []).length})`);
    toolHeader.style.marginTop = '12px';
    container.appendChild(toolHeader);
    for (const t of agentInfo.tools || []) {
      const card = el('div', 'diff-card');
      card.appendChild(el('div', 'span-head', `${t.name} [${t.readOnly ? 'readOnly' : 'write'} / ${t.executionMode}]`));
      card.appendChild(el('div', 'session-item-meta', t.description || ''));
      container.appendChild(card);
    }
  }
}
