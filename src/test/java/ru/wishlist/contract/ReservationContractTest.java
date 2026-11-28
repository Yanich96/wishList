package ru.wishlist.contract;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.ContractSupport.expect;
import static ru.wishlist.contract.DomainException.Code.*;
import static ru.wishlist.contract.WishlistService.*;

@DisplayName("Гости без регистрации: до трёх броней на один вишлист")
class ReservationContractTest {
    private final UUID owner = UUID.randomUUID();
    private final ContractSupport.MutableClock clock =
            new ContractSupport.MutableClock("2030-01-10T12:00:00Z");
    private WishlistService service;

    @BeforeEach
    void setUp() {
        service = ContractSupport.factory().wishlists(clock);
    }

    @Test
    @DisplayName("Для бронирования достаточно имени, аккаунт Telegram не требуется")
    void guestCanReserveWithoutRegisteredAccount() {
        String share = createList(null);
        UUID item = textItem(share);
        GuestSession guest = service.openGuest("  Маша  ", null);

        service.reserve(guest.token(), share, item);

        assertEquals("Маша", guest.displayName());
        assertEquals(1, service.activeReservationCount(guest.token(), share));
        assertEquals(item, service.myReservations(guest.token(), share).getFirst().id());
    }

    @Test
    @DisplayName("Гостю выдаётся непредсказуемый токен; одинаковые имена не дают доступ к чужим броням")
    void sameNamesDoNotGrantSameGuestIdentity() {
        String share = createList(null);
        UUID item = textItem(share);
        GuestSession first = service.openGuest("Маша", null);
        GuestSession second = service.openGuest("Маша", null);
        assertNotEquals(first.token(), second.token());
        assertTrue(first.token().matches("[A-Za-z0-9_-]{32,64}"));
        service.reserve(first.token(), share, item);

        assertTrue(service.myReservations(second.token(), share).isEmpty());
        expect(FORBIDDEN, () -> service.cancelReservation(second.token(), share, item));
    }

    @Test
    @DisplayName("Три позиции разрешены, четвёртая отклоняется")
    void fourthReservationIsRejected() {
        String share = createList(null);
        GuestSession guest = guest();
        for (int index = 0; index < 3; index++) {
            service.reserve(guest.token(), share, textItem(share));
        }
        UUID fourth = textItem(share);

        expect(RESERVATION_LIMIT, () -> service.reserve(guest.token(), share, fourth));
        assertEquals(3, service.activeReservationCount(guest.token(), share));
        assertEquals(fourth, service.sharedContents(share).textWishes().getFirst().id());
    }

    @Test
    @DisplayName("Лимиты независимы для разных вишлистов одного пользователя")
    void sameGuestMayReserveThreeInEachList() {
        String first = createList(null);
        String second = createList(null);
        GuestSession guest = guest();
        for (String share : List.of(first, second)) {
            for (int index = 0; index < 3; index++) {
                service.reserve(guest.token(), share, textItem(share));
            }
            assertEquals(3, service.activeReservationCount(guest.token(), share));
        }
    }

    @Test
    @DisplayName("Текст и товар по ссылке используют общий лимит списка")
    void textAndProductUseSameLimit() {
        String share = createList(null);
        UUID list = listId(share);
        GuestSession guest = guest();
        UUID product = service.addProduct(
                owner, list, "Книга", URI.create("https://ozon.ru/product/1/"), new BigDecimal("900")
        ).id();
        service.reserve(guest.token(), share, product);
        service.reserve(guest.token(), share, textItem(share));
        service.reserve(guest.token(), share, textItem(share));

        expect(RESERVATION_LIMIT, () -> service.reserve(guest.token(), share, textItem(share)));
        assertEquals(3, service.activeReservationCount(guest.token(), share));
    }

    @Test
    @DisplayName("Выбранное исчезает из текста, вкладок магазинов и ценовых результатов других гостей")
    void reservedItemsAreHiddenFromEveryPublicProjection() {
        String share = createList(null);
        UUID list = listId(share);
        UUID text = textItem(share);
        UUID product = service.addProduct(
                owner, list, "Книга", URI.create("https://ozon.ru/product/1/"), new BigDecimal("900")
        ).id();
        GuestSession guest = guest();
        service.reserve(guest.token(), share, text);
        service.reserve(guest.token(), share, product);

        assertTrue(service.sharedContents(share).textWishes().isEmpty());
        assertTrue(service.sharedContents(share).marketplaceGroups().isEmpty());
        assertTrue(service.productsFor(share, Marketplace.OZON).isEmpty());
        assertTrue(service.productsFor(
                share, Marketplace.OZON, new PriceFilter(BigDecimal.ZERO, new BigDecimal("1000"), true)
        ).isEmpty());
        assertEquals(1, service.ownerContents(owner, list).textWishes().size());
        assertEquals(1, service.ownerContents(owner, list).marketplaceGroups().get(Marketplace.OZON).size());
        assertEquals(2, service.myReservations(guest.token(), share).size());
    }

    @Test
    @DisplayName("Повторное бронирование той же позиции не тратит слот")
    void repeatedReservationIsIdempotent() {
        String share = createList(null);
        UUID item = textItem(share);
        GuestSession guest = guest();
        service.reserve(guest.token(), share, item);
        service.reserve(guest.token(), share, item);

        assertEquals(1, service.activeReservationCount(guest.token(), share));
    }

    @Test
    @DisplayName("Снятие своей брони освобождает слот и возвращает подарок в общий список")
    void cancellationMakesItemPublicAgain() {
        String share = createList(null);
        GuestSession guest = guest();
        UUID item = textItem(share);
        service.reserve(guest.token(), share, item);
        service.cancelReservation(guest.token(), share, item);
        service.cancelReservation(guest.token(), share, item);

        assertEquals(0, service.activeReservationCount(guest.token(), share));
        assertEquals(item, service.sharedContents(share).textWishes().getFirst().id());
        assertTrue(service.myReservations(guest.token(), share).isEmpty());
    }

    @Test
    @DisplayName("Нельзя управлять бронью по имени или неизвестному гостевому токену")
    void nameCannotSubstituteForSessionToken() {
        String share = createList(null);
        UUID item = textItem(share);
        GuestSession guest = guest();
        service.reserve(guest.token(), share, item);

        expect(FORBIDDEN, () -> service.cancelReservation("Маша", share, item));
        expect(FORBIDDEN, () -> service.myReservations("forged-token", share));
        expect(FORBIDDEN, () -> service.reserve(null, share, item));
    }

    @Test
    @DisplayName("Позицию нельзя бронировать или отменять через ссылку другого списка")
    void shareLinkAndItemMustBelongToSameList() {
        String first = createList(null);
        String second = createList(null);
        UUID item = textItem(first);
        GuestSession guest = guest();

        expect(NOT_FOUND, () -> service.reserve(guest.token(), second, item));
        service.reserve(guest.token(), first, item);
        expect(NOT_FOUND, () -> service.cancelReservation(guest.token(), second, item));
        assertEquals(1, service.activeReservationCount(guest.token(), first));
    }

    @Test
    @DisplayName("Владелец видит бронь, но не может удалить выбранный подарок")
    void ownerCannotDeleteReservedItem() {
        String share = createList(null);
        UUID list = listId(share);
        UUID item = textItem(share);
        GuestSession guest = guest();
        service.reserve(guest.token(), share, item);

        assertEquals(List.of(new ReservationView(item, true)), service.ownerReservations(owner, list));
        expect(RESERVED_ITEM, () -> service.removeItem(owner, list, item));
        service.cancelReservation(guest.token(), share, item);
        service.removeItem(owner, list, item);
        assertTrue(service.ownerContents(owner, list).textWishes().isEmpty());
    }

    @Test
    @DisplayName("Пользователь, уже вошедший владельцем, не бронирует свой список")
    void knownOwnerCannotReserveOwnList() {
        String share = createList(null);
        UUID item = textItem(share);
        GuestSession guest = service.openGuest("Владелец", owner);

        expect(OWN_LIST, () -> service.reserve(guest.token(), share, item));
    }

    @Test
    @DisplayName("В архивном списке новые брони и гостевой просмотр недоступны")
    void expiredListRejectsGuestOperations() {
        String share = createList(LocalDate.parse("2030-01-10"));
        UUID item = textItem(share);
        GuestSession guest = guest();
        service.reserve(guest.token(), share, item);
        UUID list = listId(share);
        clock.set("2030-01-10T21:00:00Z");

        expect(EXPIRED, () -> service.reserve(guest.token(), share, item));
        expect(EXPIRED, () -> service.myReservations(guest.token(), share));
        assertTrue(service.ownerReservations(owner, list).getFirst().reserved());
    }

    @Test
    @DisplayName("Четыре параллельных запроса дают только три брони")
    void concurrentRequestsCannotExceedThree() throws Exception {
        String share = createList(null);
        GuestSession guest = guest();
        List<Runnable> actions = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            UUID item = textItem(share);
            actions.add(() -> service.reserve(guest.token(), share, item));
        }

        List<DomainException.Code> results = concurrently(actions);

        assertEquals(3, results.stream().filter(code -> code == null).count());
        assertEquals(1, results.stream().filter(code -> code == RESERVATION_LIMIT).count());
        assertEquals(3, service.activeReservationCount(guest.token(), share));
    }

    @Test
    @DisplayName("При одновременном выборе одного подарка побеждает только один гость")
    void twoGuestsCannotReserveSameItem() throws Exception {
        String share = createList(null);
        UUID item = textItem(share);
        GuestSession first = guest();
        GuestSession second = guest();

        List<DomainException.Code> results = concurrently(List.of(
                () -> service.reserve(first.token(), share, item),
                () -> service.reserve(second.token(), share, item)
        ));

        assertEquals(1, results.stream().filter(code -> code == null).count());
        assertEquals(1, results.stream().filter(code -> code == ALREADY_RESERVED).count());
        assertTrue(service.sharedContents(share).textWishes().isEmpty());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n\t"})
    @DisplayName("Гость должен представиться непустым именем")
    void guestNameIsRequired(String name) {
        expect(VALIDATION, () -> service.openGuest(name, null));
    }

    private List<DomainException.Code> concurrently(List<Runnable> actions) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch ready = new CountDownLatch(actions.size());
            CountDownLatch start = new CountDownLatch(1);
            var futures = actions.stream().map(action -> executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Parallel test did not start in time");
                }
                try {
                    action.run();
                    return (DomainException.Code) null;
                } catch (DomainException exception) {
                    return exception.code();
                }
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<DomainException.Code> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private GuestSession guest() {
        return service.openGuest("Маша", null);
    }

    private String createList(LocalDate expiresOn) {
        ListView list = service.create(owner, new CreateList(
                "Подарки", null, expiresOn, ZoneId.of("Europe/Moscow")
        ));
        return service.share(owner, list.id());
    }

    private UUID listId(String share) {
        return service.readShared(share).id();
    }

    private UUID textItem(String share) {
        return service.addText(owner, listId(share), "Подарок " + UUID.randomUUID()).id();
    }
}
