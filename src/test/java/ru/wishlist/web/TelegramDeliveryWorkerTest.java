package ru.wishlist.web;

import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import ru.wishlist.ServerApplication;
import ru.wishlist.contract.TelegramMessenger;
import ru.wishlist.contract.WishlistService.CreateList;
import ru.wishlist.persistence.Database;
import ru.wishlist.persistence.JdbcWishlists;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {ServerApplication.class, TelegramDeliveryWorkerTest.Support.class},
        properties = {
                "spring.datasource.url=jdbc:h2:mem:telegram-worker;DB_CLOSE_DELAY=-1",
                "wishlist.telegram.enabled=true",
                "wishlist.telegram.worker-enabled=true",
                "wishlist.telegram.delivery-delay-ms=50",
                "wishlist.telegram.bot-token=12345:test_transport_not_used",
                "wishlist.telegram.bot-username=wishlist_worker_tests_bot",
                "wishlist.telegram.webhook-secret=worker_webhook_secret_32_characters",
                "wishlist.otp-secret=worker_otp_secret_32_characters_long"
        }
)
class TelegramDeliveryWorkerTest {
    @Autowired
    Database database;

    @Autowired
    JdbcWishlists wishlists;

    @Autowired
    CapturingMessenger messenger;

    @Test
    void savedReservationIsDeliveredByTheScheduledWorkerWithoutManualDispatch() throws Exception {
        UUID owner = UUID.randomUUID();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id) VALUES (?,?,?,?)",
                owner.toString(), "worker_owner", "worker_owner", 777001L);
        var list = wishlists.create(owner, new CreateList("Праздник", null, null, ZoneId.of("Europe/Moscow")));
        var gift = wishlists.addText(owner, list.id(), "Подарок из фоновой очереди");
        var guest = wishlists.openGuest("Гость", null);
        wishlists.reserve(guest.token(), wishlists.share(owner, list.id()), gift.id());
        assertTrue(messenger.arrived.await(8, TimeUnit.SECONDS), "Scheduled worker did not deliver the notification");
        assertEquals(777001L, messenger.chat.get());
        assertTrue(messenger.text.get().contains("Подарок из фоновой очереди"));
    }

    @TestConfiguration
    static class Support {
        @Bean
        @Primary
        CapturingMessenger capturingMessenger() { return new CapturingMessenger(); }
    }

    static final class CapturingMessenger implements TelegramMessenger {
        final CountDownLatch arrived = new CountDownLatch(1);
        final AtomicReference<Long> chat = new AtomicReference<>();
        final AtomicReference<String> text = new AtomicReference<>();

        public void sendText(long chatId, String message) {
            chat.set(chatId);
            text.set(message);
            arrived.countDown();
        }
    }
}
