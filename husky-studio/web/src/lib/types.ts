export type SessionStatus = 'IDLE' | 'RUNNING' | 'WAITING_APPROVAL';

export type ReasoningEffort = 'NONE' | 'LOW' | 'MEDIUM' | 'HIGH';

export interface TokenUsage {
  inputTokens: number;
  outputTokens: number;
  cacheReadTokens: number;
  cacheWriteTokens: number;
  totalTokens: number;
}

export interface PendingApproval {
  approvalId: string;
  toolCallId: string;
  toolName: string;
  argumentsJson: string;
  reason: string;
  timestamp: string;
}

export interface ModelMeta {
  id: string;
  provider: string;
  displayName: string;
  source: string;
  contextWindow: number;
  maxOutputTokens: number;
  live: boolean;
  capabilities: {
    toolCalling: boolean;
    thinking: boolean;
    vision: boolean;
    promptCaching: boolean;
  };
}

export interface ToolMeta {
  name: string;
  description: string;
  readOnly: boolean;
  executionMode: string;
}

export interface ProfileMeta {
  id: string;
  name: string;
  description: string;
  defaultPermissionMode: string;
  tools: ToolMeta[];
  starterPrompts: string[];
}

export interface PermissionModeMeta {
  id: string;
  label: string;
  description: string;
}

export interface SkillMeta {
  name: string;
  description: string;
  license?: string;
  metadata?: Record<string, string>;
  resources: string[];
}

export interface SkillDetail {
  profileId: string;
  name: string;
  description: string;
  license?: string;
  compatibility?: string;
  allowedTools: string[];
  metadata: Record<string, string>;
  body: string;
  resources: Array<{ relativePath: string; sizeBytes: number }>;
}

export interface DeepSeekBalanceEntry {
  currency: string;
  totalBalance: string;
  grantedBalance: string;
  toppedUpBalance: string;
}

export interface DeepSeekBalanceResult {
  configured: boolean;
  available: boolean;
  balances: DeepSeekBalanceEntry[];
  error?: string | null;
}

export interface StudioMeta {
  name: string;
  version: string;
  workspaceDir: string;
  osSandboxEnabled: boolean;
  osSandboxCapability: string;
  webToolsEnabled?: boolean;
  defaultProfileId: string;
  defaultModelId: string;
  models: ModelMeta[];
  profiles: ProfileMeta[];
  permissionModes: PermissionModeMeta[];
  skills: Record<string, SkillMeta[]>;
  mcpTools: Array<{ name: string; description: string; readOnly: boolean }>;
}

export interface SessionSummary {
  id: string;
  title: string | null;
  profileId: string;
  modelId: string;
  reasoningEffort: string;
  permissionMode: string;
  status: SessionStatus;
  pendingApprovals: PendingApproval[];
  entryCount: number;
  messageCount: number;
  parentSessionId: string | null;
  parentEntryId: string | null;
  leafEntryId: string | null;
  createdAt: string;
  updatedAt: string;
  usage: TokenUsage;
}

export interface SessionEntryBlock {
  type: 'text' | 'thinking' | 'tool_call' | 'tool_result' | 'image';
  text?: string;
  thinking?: string;
  id?: string;
  name?: string;
  argumentsJson?: string;
  toolCallId?: string;
  toolName?: string;
  content?: string;
  isError?: boolean;
  url?: string;
  mediaType?: string;
}

export interface SessionEntry {
  id: string;
  parentId: string | null;
  timestamp: string;
  entryType: 'message' | 'compaction' | 'state_patch' | 'model_change' | 'session_info' | 'custom';
  role?: 'user' | 'assistant' | 'tool' | 'system';
  metadata?: Record<string, unknown>;
  blocks?: SessionEntryBlock[];
  stopReason?: string;
  usage?: TokenUsage;
  summary?: string;
  firstKeptEntryId?: string;
  tokensBefore?: number;
  namespace?: string;
  patch?: Record<string, unknown>;
  providerId?: string;
  modelId?: string;
  reasoningEffort?: string;
  title?: string;
  type?: string;
  payload?: Record<string, unknown>;
}

export interface SessionDetail extends SessionSummary {
  entries: SessionEntry[];
  projectedState: Record<string, Record<string, unknown>>;
}

export interface WorkspaceFileEntry {
  path: string;
  directory: boolean;
  sizeBytes: number;
  lastModified: string | null;
}

export interface WorkspaceFileContent {
  path: string;
  content: string;
  bytes: number;
  truncated: boolean;
}

export interface LiveToolCall {
  id: string;
  name: string;
  argumentsJson: string;
  status: 'streaming' | 'running' | 'waiting_approval' | 'completed' | 'error';
  progressMessages: string[];
  resultContent?: string;
  isError?: boolean;
  durationMs?: number;
  details?: Record<string, unknown>;
}

export interface LiveApproval {
  approvalId: string;
  toolCallId: string;
  toolName: string;
  argumentsJson: string;
  reason: string;
  status: 'pending' | 'approved' | 'rejected';
  resolutionReason?: string;
}

export interface LiveEventNotice {
  id: string;
  kind: 'steering' | 'compaction' | 'model' | 'permission' | 'doom_loop' | 'error';
  message: string;
  timestamp: number;
}

export interface LiveAssistantTurn {
  runId: string;
  thinking: string;
  thinkingStreaming: boolean;
  text: string;
  textStreaming: boolean;
  toolCalls: LiveToolCall[];
  approvals: LiveApproval[];
  notices: LiveEventNotice[];
  outcome?: string;
  usage?: TokenUsage;
}

export interface UserMessageImage {
  url: string;
  mediaType?: string;
  name?: string;
}

export interface TrajectoryItem {
  id: string;
  entryId?: string;
  kind: 'user' | 'assistant' | 'compaction' | 'notice';
  userText?: string;
  userImages?: UserMessageImage[];
  isSteering?: boolean;
  timestamp?: string;
  assistantTurn?: LiveAssistantTurn;
  compactionSummary?: string;
  compactionTokensBefore?: number;
  noticeText?: string;
}
