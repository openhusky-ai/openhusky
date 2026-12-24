package dev.openhusky.core.schedule;

/**
 * 定时任务跨节点变更提示通道（RFC-031 §3.3.1）。
 *
 * <p>通知仅作为“重新计算最近可领取时间”的建议信号，绝不直接触发业务执行。
 * {@link ScheduleStore} 始终是到期、租约与领取权的唯一权威来源；
 * 丢失或乱序的通知由有界兜底复查兜住。</p>
 */
public interface ScheduleWakeupChannel extends AutoCloseable {

    /**
     * 发送“计划可能出现更早可领取时间”的提示；必须在事务提交后调用且不得影响已提交结果。
     */
    default void publishScheduleChanged() {
    }

    /**
     * 订阅跨节点定时任务变更提示；回调必须非阻塞、快速返回。
     */
    default AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
        return () -> {};
    }

    /**
     * 当前订阅通道是否已完成确认并处于健康状态。默认返回 {@code false} 以保持有界普通复查。
     */
    default boolean isHealthy() {
        return false;
    }

    /**
     * 订阅健康与降级状态切换通知；断连应立即回调以打断长等待，重连补查后再次回调。
     */
    default AutoCloseable onHealthChange(Runnable onHealthChange) {
        return () -> {};
    }

    @Override
    default void close() {
    }

    static ScheduleWakeupChannel noop() {
        return NoopScheduleWakeupChannel.INSTANCE;
    }
}
