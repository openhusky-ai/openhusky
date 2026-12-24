package dev.openhusky.core.schedule;

/**
 * 无可用通知通道时共用的空实现。
 */
final class NoopScheduleWakeupChannel implements ScheduleWakeupChannel {

    static final NoopScheduleWakeupChannel INSTANCE = new NoopScheduleWakeupChannel();
    private static final AutoCloseable NOOP_SUBSCRIPTION = () -> {};

    private NoopScheduleWakeupChannel() {
    }

    @Override
    public AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
        return NOOP_SUBSCRIPTION;
    }

    @Override
    public AutoCloseable onHealthChange(Runnable onHealthChange) {
        return NOOP_SUBSCRIPTION;
    }
}
