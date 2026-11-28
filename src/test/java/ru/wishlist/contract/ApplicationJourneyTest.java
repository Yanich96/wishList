package ru.wishlist.contract;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.ContractSupport.expect;
import static ru.wishlist.contract.DomainException.Code.EXPIRED;
import static ru.wishlist.contract.TelegramAuthService.*;
import static ru.wishlist.contract.WishlistService.*;

@DisplayName("Сквозной сценарий сервисного слоя")
class ApplicationJourneyTest {
    @Test
    @DisplayName("Два владельца через Telegram, общий список, гость, цена и архив")
    void registeredOwnersAndAnonymousGuestUseSameApplicationServices() {
        var clock = new ContractSupport.MutableClock("2030-01-10T12:00:00Z");
        var telegram = new ContractSupport.RecordingTelegram();
        AtomicInteger codeSequence = new AtomicInteger(123455);
        ServiceFactory factory = ContractSupport.factory();
        TelegramAuthService auth = factory.auth(
                clock,
                telegram,
                () -> String.format("%06d", codeSequence.incrementAndGet()),
                new ServiceFactory.AuthPolicy(
                        "wishlist_test_bot", "test-secret", Duration.ofMinutes(10),
                        Duration.ofMinutes(5), Duration.ofSeconds(60), 5
                )
        );
        WishlistService wishlists = factory.wishlists(clock);
        Account alice = register(auth, telegram, "alice", 8000000001L, 1);
        Account bob = register(auth, telegram, "bob", 8000000002L, 2);
        ListView list = wishlists.create(alice.id(), new CreateList(
                "Наш праздник", LocalDate.parse("2030-01-10"), LocalDate.parse("2030-01-11"),
                ZoneId.of("Europe/Moscow")
        ));
        wishlists.acceptFriend(bob.id(), wishlists.inviteFriend(alice.id()).token());
        wishlists.addFriendAsOwner(alice.id(), list.id(), bob.id());
        ProductWish gift = wishlists.addProduct(
                bob.id(), list.id(), "Книга", URI.create("https://ozon.ru/product/1/"), new BigDecimal("900")
        );
        String profile = wishlists.shareProfile(alice.id());
        SharedList shared = wishlists.readProfile(profile, 0, 20).items().getFirst();
        assertEquals(1, wishlists.productsFor(
                shared.shareToken(), Marketplace.OZON,
                new PriceFilter(BigDecimal.ZERO, new BigDecimal("1000"), false)
        ).size());

        GuestSession guest = wishlists.openGuest("Катя", null);
        wishlists.reserve(guest.token(), shared.shareToken(), gift.id());

        assertTrue(wishlists.sharedContents(shared.shareToken()).marketplaceGroups().isEmpty());
        assertEquals(gift.id(), wishlists.myReservations(guest.token(), shared.shareToken()).getFirst().id());
        assertEquals(Set.of(alice.id(), bob.id()), wishlists.readAsOwner(bob.id(), list.id()).owners());
        assertEquals(1, wishlists.ownerContents(bob.id(), list.id()).marketplaceGroups().size());

        clock.set("2030-01-11T21:00:00Z");

        assertTrue(wishlists.readProfile(profile, 0, 20).items().isEmpty());
        expect(EXPIRED, () -> wishlists.readShared(shared.shareToken()));
        assertEquals(State.ARCHIVED, wishlists.readAsOwner(alice.id(), list.id()).state());
        assertEquals(1, wishlists.ownerContents(bob.id(), list.id()).marketplaceGroups().size());
    }

    private Account register(
            TelegramAuthService auth,
            ContractSupport.RecordingTelegram telegram,
            String login,
            long telegramId,
            long updateId
    ) {
        String browser = "browser-" + login;
        Challenge challenge = auth.begin(new LoginRequest(login, "@" + login, browser));
        String startToken = challenge.botStartUrl().getRawQuery().substring("start=".length());
        auth.onBotStart("test-secret", new BotStart(
                updateId, startToken, telegramId, telegramId, login, true
        ));
        return auth.verify(challenge.id(), browser, telegram.lastCode());
    }
}
