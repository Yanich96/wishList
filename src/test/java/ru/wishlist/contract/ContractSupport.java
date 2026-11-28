package ru.wishlist.contract;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import ru.wishlist.persistence.JdbcServiceFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class ContractSupport {
    private ContractSupport() {}

    static ServiceFactory factory() {
        String className = System.getProperty("wishlist.test.factory");
        if (className == null || className.isBlank()) {
            return new JdbcServiceFactory();
        }
        try {
            return (ServiceFactory) Class.forName(className).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot load wishlist.test.factory: " + className, exception);
        }
    }

    static void expect(DomainException.Code code, Runnable action) {
        DomainException exception = assertThrows(DomainException.class, action::run);
        assertEquals(code, exception.code());
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        private final ZoneId zone;

        MutableClock(String now) {
            this(new AtomicReference<>(Instant.parse(now)), ZoneOffset.UTC);
        }

        private MutableClock(AtomicReference<Instant> now, ZoneId zone) {
            this.now = now;
            this.zone = zone;
        }

        void advance(Duration duration) {
            now.updateAndGet(instant -> instant.plus(duration));
        }

        void set(String value) {
            now.set(Instant.parse(value));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(now, newZone);
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    static final class RecordingTelegram implements TelegramAuthService.MessageSender {
        record Delivery(long chatId, String code) {}

        final List<Delivery> deliveries = new ArrayList<>();
        boolean unavailable;

        @Override
        public void sendCode(long chatId, String code) {
            if (unavailable) {
                throw new IllegalStateException("Test Telegram transport is unavailable");
            }
            deliveries.add(new Delivery(chatId, code));
        }

        String lastCode() {
            return deliveries.getLast().code();
        }
    }

}
