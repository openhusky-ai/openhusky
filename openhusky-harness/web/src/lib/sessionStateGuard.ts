export type SessionFieldMutation = 'model' | 'effort' | 'permission';
export type SessionMutationKind = SessionFieldMutation | 'detail';

export interface SessionMutationToken {
  readonly sessionId: string;
  readonly viewSeq: number;
  readonly kind: SessionMutationKind;
  readonly seq: number;
}

export interface SessionDetailLike {
  id: string;
  modelId: string;
  reasoningEffort: string;
  permissionMode: string;
  updatedAt: string;
}

export interface SessionFieldPatchSource {
  id: string;
  modelId: string;
  reasoningEffort: string;
  permissionMode: string;
  updatedAt: string;
}

interface PerSessionSeqState {
  nextSeq: number;
  latestByKind: Partial<Record<SessionMutationKind, number>>;
}

/**
 * Pure state guard preventing cross-session contamination and same-session
 * out-of-order response rollbacks when async session mutations/refreshes race.
 */
export class SessionStateGuard {
  private viewSeq = 0;
  private readonly perSession = new Map<string, PerSessionSeqState>();

  beginView(): number {
    this.viewSeq += 1;
    return this.viewSeq;
  }

  currentViewSeq(): number {
    return this.viewSeq;
  }

  isCurrentView(viewSeq: number): boolean {
    return this.viewSeq === viewSeq;
  }

  beginMutation(sessionId: string, kind: SessionMutationKind): SessionMutationToken {
    let state = this.perSession.get(sessionId);
    if (!state) {
      state = { nextSeq: 0, latestByKind: {} };
      this.perSession.set(sessionId, state);
    }
    state.nextSeq += 1;
    const seq = state.nextSeq;
    state.latestByKind[kind] = seq;
    return {
      sessionId,
      viewSeq: this.viewSeq,
      kind,
      seq,
    };
  }

  canApply(token: SessionMutationToken, activeSessionId: string | null): boolean {
    if (activeSessionId !== token.sessionId) {
      return false;
    }
    if (this.viewSeq !== token.viewSeq) {
      return false;
    }
    const state = this.perSession.get(token.sessionId);
    if (!state) {
      return false;
    }
    if (state.latestByKind[token.kind] !== token.seq) {
      return false;
    }
    if (token.kind !== 'detail') {
      const latestDetail = state.latestByKind.detail ?? 0;
      if (latestDetail > token.seq) {
        return false;
      }
    }
    return true;
  }

  applyFieldPatch<T extends SessionDetailLike>(
    prev: T | null,
    incoming: SessionFieldPatchSource,
    token: SessionMutationToken,
    activeSessionId: string | null,
  ): T | null {
    if (token.kind === 'detail') {
      return prev;
    }
    if (!prev || prev.id !== token.sessionId || incoming.id !== token.sessionId) {
      return prev;
    }
    if (!this.canApply(token, activeSessionId)) {
      return prev;
    }
    if (token.kind === 'model') {
      return {
        ...prev,
        modelId: incoming.modelId,
        updatedAt: incoming.updatedAt,
      };
    }
    if (token.kind === 'effort') {
      return {
        ...prev,
        reasoningEffort: incoming.reasoningEffort,
        updatedAt: incoming.updatedAt,
      };
    }
    return {
      ...prev,
      permissionMode: incoming.permissionMode,
      updatedAt: incoming.updatedAt,
    };
  }

  applyDetail<T extends SessionDetailLike>(
    prev: T | null,
    incoming: T,
    token: SessionMutationToken,
    activeSessionId: string | null,
  ): T | null {
    if (token.kind !== 'detail') {
      return prev;
    }
    if (incoming.id !== token.sessionId) {
      return prev;
    }
    if (prev !== null && prev.id !== token.sessionId) {
      return prev;
    }
    if (!this.canApply(token, activeSessionId)) {
      return prev;
    }
    if (!prev) {
      return incoming;
    }
    const latestByKind = this.perSession.get(token.sessionId)?.latestByKind;
    if (!latestByKind) {
      return incoming;
    }
    const keepModel = (latestByKind.model ?? 0) > token.seq;
    const keepEffort = (latestByKind.effort ?? 0) > token.seq;
    const keepPermission = (latestByKind.permission ?? 0) > token.seq;
    if (!keepModel && !keepEffort && !keepPermission) {
      return incoming;
    }
    return {
      ...incoming,
      modelId: keepModel ? prev.modelId : incoming.modelId,
      reasoningEffort: keepEffort ? prev.reasoningEffort : incoming.reasoningEffort,
      permissionMode: keepPermission ? prev.permissionMode : incoming.permissionMode,
    };
  }

  clearSession(sessionId: string): void {
    this.perSession.delete(sessionId);
  }
}

export function createSessionStateGuard(): SessionStateGuard {
  return new SessionStateGuard();
}
