/**
 * AgentLoop.runTurn 负责单轮推理。DirectTurnHost 在会话租约内处理即时执行，
 * DurableTurnHost 在调用方已持有的租约内恢复检查点、执行可继续的阶段并返回结果。
 * 持久化工作线程负责心跳、重试和最终状态提交，详见 RFC-028 和 RFC-029。
 */
package dev.openhusky.core.runtime;
