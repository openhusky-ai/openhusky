export type SessionStatus = 'IDLE' | 'RUNNING' | 'WAITING_APPROVAL';

export type ReasoningEffort = 'NONE' | 'LOW' | 'MEDIUM' | 'HIGH';

export type ConfigMode = 'editable' | 'readonly';

export type ProviderProtocol =
  | 'OPENAI_CHAT_COMPLETIONS'
  | 'OPENAI_RESPONSES'
  | 'ANTHROPIC_MESSAGES'
  | 'GOOGLE_GEMINI'
  | 'LITELLM_PROXY';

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
  providerId?: string;
  protocol?: string;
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

export interface McpServerStatusDto {
  name: string;
  transport: string;
  enabled: boolean;
  state: 'CONNECTED' | 'AUTH_REQUIRED' | 'ERROR' | 'DISABLED';
  tools: string[];
  error: string | null;
  oauthStatus: 'none' | 'needs_auth' | 'authorized' | 'expired';
  oauthExpiresAt: string | null;
  oauthScope: string | null;
  source: string;
}

export interface HarnessMeta {
  name: string;
  version: string;
  configMode?: ConfigMode;
  workspaceDir: string;
  osSandboxEnabled: boolean;
  osSandboxCapability: string;
  webToolsEnabled?: boolean;
  maxStepsPerTurn?: number;
  defaultProfileId: string;
  defaultModelId: string;
  models: ModelMeta[];
  profiles: ProfileMeta[];
  permissionModes: PermissionModeMeta[];
  skills: Record<string, SkillMeta[]>;
  mcpTools: Array<{ name: string; description: string; readOnly: boolean }>;
  mcpServers?: McpServerStatusDto[];
}

export interface ModelEntryDto {
  id: string;
  modelId: string;
  displayName: string;
  contextWindow: number;
  maxOutputTokens: number;
  vision: boolean;
  reasoning: boolean;
  toolCalling: boolean;
  promptCaching: boolean;
  enabled: boolean;
}

export interface ProviderConfigDto {
  id: string;
  name: string;
  protocol: ProviderProtocol;
  baseUrl: string;
  hasApiKey: boolean;
  maskedApiKey: string | null;
  defaultHeaders: Record<string, string>;
  enabled: boolean;
  models: ModelEntryDto[];
}

export interface EnvProviderSummaryDto {
  id: string;
  name: string;
  protocol: string;
  source: string;
  readOnly: boolean;
  enabled: boolean;
  models: Array<{
    id: string;
    displayName: string;
    contextWindow: number;
    maxOutputTokens: number;
    capabilities: ModelMeta['capabilities'];
  }>;
}

export interface ProviderUpsertPayload {
  id?: string;
  name: string;
  protocol: ProviderProtocol;
  baseUrl: string;
  apiKey?: string;
  clearApiKey?: boolean;
  defaultHeaders?: Record<string, string>;
  enabled: boolean;
  models: ModelEntryDto[];
}

export interface ProviderTestResult {
  ok: boolean;
  latencyMs: number;
  discoveredModels: Array<{
    id: string;
    displayName: string;
    contextWindow?: number | null;
    maxOutputTokens?: number | null;
  }>;
  error: string | null;
}

export interface WebSearchSettingsDto {
  enabled: boolean;
  configuredEnabled: boolean | null;
  hasApiKey: boolean;
  maskedApiKey: string | null;
  hasUiApiKey: boolean;
  hasEnvApiKey: boolean;
  source: 'ui' | 'env' | 'none';
  deepseekBaseUrl: string;
}

export interface McpOAuthDto {
  clientId: string | null;
  hasClientSecret: boolean;
  maskedClientSecret: string | null;
  scopes: string[];
  authorizationServerUrl: string | null;
}

export interface McpServerDto {
  name: string;
  transport: 'streamable-http' | 'stdio';
  enabled: boolean;
  timeoutSeconds: number;
  trustReadOnlyHint: boolean;
  url: string | null;
  headers: Record<string, string>;
  oauthEnabled: boolean;
  oauth: McpOAuthDto;
  command: string | null;
  args: string[];
  env: Record<string, string>;
  workingDirectory: string | null;
  source: 'ui' | 'file';
  readOnly: boolean;
  state: 'CONNECTED' | 'AUTH_REQUIRED' | 'ERROR' | 'DISABLED';
  tools: string[];
  error: string | null;
  oauthStatus: 'none' | 'needs_auth' | 'authorized' | 'expired';
  oauthExpiresAt: string | null;
  oauthScope: string | null;
}

export interface McpServerUpsertPayload {
  name: string;
  transport: 'streamable-http' | 'stdio';
  enabled: boolean;
  timeoutSeconds: number;
  trustReadOnlyHint: boolean;
  url?: string;
  headers?: Record<string, string>;
  oauthEnabled?: boolean;
  clearClientSecret?: boolean;
  oauth?: {
    clientId?: string;
    clientSecret?: string;
    scopes?: string[];
    authorizationServerUrl?: string;
  };
  command?: string;
  args?: string[];
  env?: Record<string, string>;
  workingDirectory?: string;
}

export interface McpOAuthStartResult {
  authorizationUrl: string;
  state: string;
}

export interface HarnessSettingsResponse {
  configMode: ConfigMode;
  maxStepsPerTurn: number;
  providers: {
    env: EnvProviderSummaryDto[];
    ui: ProviderConfigDto[];
  };
  webSearch: WebSearchSettingsDto;
  mcpServers: McpServerDto[];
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
  contextTokens?: number;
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

export interface LiveRetryEvent {
  id: string;
  attempt: number;
  maxRetries: number;
  delayMs: number;
  nextRetryAt: number;
  reason: string;
  status: 'waiting' | 'retrying' | 'completed';
  timestamp: number;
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
  retries?: LiveRetryEvent[];
  notices: LiveEventNotice[];
  outcome?: string;
  usage?: TokenUsage;
  stepCount?: number;
  generationMs?: number;
  stepFirstTokenAt?: number;
  hasStepUsage?: boolean;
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
