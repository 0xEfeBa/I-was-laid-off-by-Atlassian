package dev.triedge.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.web.server.GracefulShutdownCallback;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;

class DrainOnShutdownTest {

    private final List<Object> events = new ArrayList<>();
    private final ApplicationEventPublisher publisher = events::add;

    @Test
    void stoppingRefusesTrafficAndWaitsBeforeTheServerStops() {
        DrainOnShutdown drain = new DrainOnShutdown(publisher, Duration.ofMillis(300));
        drain.start();

        long started = System.nanoTime();
        drain.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(events).singleElement()
                .isInstanceOfSatisfying(AvailabilityChangeEvent.class,
                        event -> assertThat(event.getState()).isEqualTo(ReadinessState.REFUSING_TRAFFIC));
        assertThat(drain.isRunning()).isFalse();
    }

    @Test
    void itStopsBeforeEveryOtherLifecycleIncludingTheWebServer() {
        DrainOnShutdown drain = new DrainOnShutdown(publisher, Duration.ZERO);

        assertThat(drain.getPhase()).isEqualTo(Integer.MAX_VALUE).isGreaterThan(SmartLifecycle.DEFAULT_PHASE - 1024);
    }

    @Test
    void aZeroDrainStillRefusesTraffic() {
        DrainOnShutdown drain = new DrainOnShutdown(publisher, Duration.ZERO);
        drain.start();

        drain.stop();

        assertThat(events).hasSize(1);
    }

    @SuppressWarnings("unused")
    private static final Class<?> ON_THE_CLASSPATH = GracefulShutdownCallback.class;
}
