package ru.wishlist.contract;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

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

@DisplayName("Несколько вишлистов, даты, срок жизни и владельцы")
class WishlistLifecycleContractTest {
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");

    private final ContractSupport.MutableClock clock =
            new ContractSupport.MutableClock("2030-01-10T12:00:00Z");
    private WishlistService service;

    @BeforeEach
    void setUp() {
        service = ContractSupport.factory().wishlists(clock);
    }

    @Test
    @DisplayName("Пользователь может иметь отдельные списки на разные даты")
    void createsListsForIndependentOccasions() {
        ListView birthday = service.create(OWNER, request("День рождения", "2030-05-10", null));
        ListView newYear = service.create(OWNER, request("Новый год", "2030-12-31", null));

        assertNotEquals(birthday.id(), newYear.id());
        assertEquals(LocalDate.parse("2030-05-10"), birthday.occasionDate());
        assertEquals(LocalDate.parse("2030-12-31"), newYear.occasionDate());
        assertEquals(Set.of(OWNER), birthday.owners());
        assertEquals(2, service.owned(OWNER, 0, 20).total());
    }

    @Test
    @DisplayName("Названия и даты могут совпадать: списки различаются по ID")
    void sameTitleAndOccasionDoNotOverwriteList() {
        CreateList request = request("Праздник", "2030-05-10", null);
        ListView first = service.create(OWNER, request);
        ListView second = service.create(OWNER, request);

        assertNotEquals(first.id(), second.id());
        assertEquals(2, service.owned(OWNER, 0, 20).total());
    }

    @Test
    @DisplayName("Большая коллекция списков доступна постранично без потерь и повторений")
    void supportsManyListsWithStablePagination() {
        Set<UUID> created = new HashSet<>();
        for (int index = 0; index < 125; index++) {
            created.add(service.create(OWNER, request("Список " + index, "2030-05-10", null)).id());
        }
        Set<UUID> loaded = new HashSet<>();
        for (int page = 0; page < 5; page++) {
            Page<ListView> result = service.owned(OWNER, page, 25);
            assertEquals(125, result.total());
            assertEquals(page, result.page());
            assertEquals(25, result.size());
            assertEquals(25, result.items().size());
            assertEquals(result.items(), service.owned(OWNER, page, 25).items());
            for (ListView item : result.items()) {
                assertTrue(loaded.add(item.id()), "Pages must not repeat a list");
            }
        }
        assertEquals(created, loaded);
        assertTrue(service.owned(OWNER, 5, 25).items().isEmpty());
    }

    @Test
    @DisplayName("Пользователь получает только принадлежащие ему списки")
    void ownerCollectionDoesNotExposeAnotherUsersLists() {
        service.create(OWNER, request("Личный список", null, null));
        service.create(OTHER, request("Чужой список", null, null));

        Page<ListView> result = service.owned(OWNER, 0, 20);

        assertEquals(1, result.total());
        assertEquals("Личный список", result.items().getFirst().title());
    }

    @Test
    @DisplayName("Дата праздника необязательна и не определяет срок жизни списка")
    void occasionIsIndependentOfExpiration() {
        ListView list = service.create(OWNER, request("Когда-нибудь", null, null));

        assertNull(list.occasionDate());
        assertNull(list.expiresOn());
        assertEquals(State.ACTIVE, list.state());
    }

    @Test
    @DisplayName("Бессрочный список остаётся активным спустя десятилетия после праздника")
    void infiniteListNeverExpiresBecauseOccasionPassed() {
        ListView list = service.create(OWNER, request("День рождения", "2030-01-11", null));
        String token = service.share(OWNER, list.id());
        clock.set("2080-01-10T12:00:00Z");

        assertEquals(State.ACTIVE, service.readAsOwner(OWNER, list.id()).state());
        assertEquals(list.id(), service.readShared(token).id());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2030-05-09", "2030-05-10"})
    @DisplayName("Срок доступности должен быть строго позже даты праздника")
    void expirationMustFollowOccasionWhenCreating(String expiration) {
        expect(EXPIRATION_BEFORE_OCCASION, () -> service.create(
                OWNER, request("День рождения", "2030-05-10", expiration)));
        assertEquals(0, service.owned(OWNER, 0, 20).total());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2030-05-09", "2030-05-10"})
    @DisplayName("При изменении срока нельзя завершить доступ до праздника или в тот же день")
    void rejectedExpirationChangePreservesExistingDate(String expiration) {
        ListView list = service.create(OWNER, request("День рождения", "2030-05-10", "2030-05-11"));
        expect(EXPIRATION_BEFORE_OCCASION, () -> service.changeExpiration(
                OWNER, list.id(), LocalDate.parse(expiration)));
        assertEquals(LocalDate.parse("2030-05-11"), service.readAsOwner(OWNER, list.id()).expiresOn());
    }

    @Test
    @DisplayName("Следующий день после праздника допустим при создании и изменении срока")
    void expirationDayAfterOccasionIsValid() {
        ListView list = service.create(OWNER, request("День рождения", "2030-05-10", "2030-05-11"));
        assertEquals(LocalDate.parse("2030-05-11"), list.expiresOn());
        service.changeExpiration(OWNER, list.id(), null);
        assertNull(service.readAsOwner(OWNER, list.id()).expiresOn());
        service.changeExpiration(OWNER, list.id(), LocalDate.parse("2030-05-11"));
        assertEquals(LocalDate.parse("2030-05-11"), service.readAsOwner(OWNER, list.id()).expiresOn());
    }

    @Test
    @DisplayName("Выбранная дата включительна: список активен до конца дня в своей зоне")
    void expiresAtStartOfNextLocalDay() {
        ListView list = service.create(OWNER, request("До 15 января", null, "2030-01-15"));
        String token = service.share(OWNER, list.id());
        clock.set("2030-01-15T20:59:59Z");

        assertEquals(State.ACTIVE, service.readShared(token).state());

        clock.advance(Duration.ofSeconds(1));

        assertEquals(State.ARCHIVED, service.readAsOwner(OWNER, list.id()).state());
        expect(EXPIRED, () -> service.readShared(token));
    }

    @Test
    @DisplayName("Срок жизни учитывает часовой пояс списка, включая переход летнего времени")
    void expirationUsesListTimezoneAndDaylightSaving() {
        ListView list = service.create(OWNER, new CreateList(
                "Берлинский праздник",
                null,
                LocalDate.parse("2030-03-31"),
                ZoneId.of("Europe/Berlin")
        ));
        clock.set("2030-03-31T21:59:59Z");
        assertEquals(State.ACTIVE, service.readAsOwner(OWNER, list.id()).state());

        clock.advance(Duration.ofSeconds(1));

        assertEquals(State.ARCHIVED, service.readAsOwner(OWNER, list.id()).state());
    }

    @Test
    @DisplayName("Список можно создать на сегодняшний день")
    void expirationTodayIsValidUntilMidnight() {
        ListView list = service.create(OWNER, request("Сегодня", null, "2030-01-10"));

        assertEquals(State.ACTIVE, list.state());
        assertEquals(LocalDate.parse("2030-01-10"), list.expiresOn());
    }

    @Test
    @DisplayName("Нельзя создать список с уже прошедшим сроком жизни")
    void pastExpirationIsRejectedWithoutCreatingList() {
        expect(VALIDATION, () -> service.create(OWNER, request("Вчера", null, "2030-01-09")));
        assertEquals(0, service.owned(OWNER, 0, 20).total());
    }

    @Test
    @DisplayName("Владелец может заменить дату истечения на бессрочное хранение")
    void ownerCanMakeActiveListInfinite() {
        ListView list = service.create(OWNER, request("Подарки", null, "2030-01-15"));
        service.changeExpiration(OWNER, list.id(), null);
        clock.set("2080-01-10T12:00:00Z");

        ListView result = service.readAsOwner(OWNER, list.id());
        assertNull(result.expiresOn());
        assertEquals(State.ACTIVE, result.state());
    }

    @Test
    @DisplayName("Владелец может назначить срок жизни бессрочному списку")
    void ownerCanSetExpiration() {
        ListView list = service.create(OWNER, request("Подарки", null, null));
        service.changeExpiration(OWNER, list.id(), LocalDate.parse("2030-01-15"));

        assertEquals(LocalDate.parse("2030-01-15"), service.readAsOwner(OWNER, list.id()).expiresOn());
    }

    @Test
    @DisplayName("Архив остаётся у владельца и доступен в коллекции без физического удаления")
    void expiredListRemainsInOwnerArchive() {
        ListView list = service.create(OWNER, request("На память", null, "2030-01-10"));
        TextWish wish = service.addText(OWNER, list.id(), "Поездка к морю");
        clock.set("2030-01-11T00:00:00Z");

        assertEquals(State.ARCHIVED, service.readAsOwner(OWNER, list.id()).state());
        assertEquals(1, service.owned(OWNER, 0, 20).total());
        assertEquals(list.id(), service.owned(OWNER, 0, 20).items().getFirst().id());
        assertEquals(wish, service.ownerContents(OWNER, list.id()).textWishes().getFirst());
    }

    @Test
    @DisplayName("Архивные списки доступны только для чтения")
    void expiredListRejectsEditsAndCannotBeReopenedImplicitly() {
        ListView list = service.create(OWNER, request("Архив", null, "2030-01-10"));
        UUID item = service.addText(OWNER, list.id(), "Книга").id();
        clock.set("2030-01-11T00:00:00Z");

        expect(ARCHIVED, () -> service.addText(OWNER, list.id(), "Ещё книга"));
        expect(ARCHIVED, () -> service.removeItem(OWNER, list.id(), item));
        expect(ARCHIVED, () -> service.changeExpiration(OWNER, list.id(), null));
        expect(ARCHIVED, () -> service.inviteOwner(OWNER, list.id()));
    }

    @Test
    @DisplayName("Посторонний не может читать владельческий архив, добавлять желания и менять срок")
    void nonOwnerCannotManageList() {
        ListView list = service.create(OWNER, request("Личный", null, null));

        expect(FORBIDDEN, () -> service.readAsOwner(OTHER, list.id()));
        expect(FORBIDDEN, () -> service.ownerContents(OTHER, list.id()));
        expect(FORBIDDEN, () -> service.addText(OTHER, list.id(), "Мой текст"));
        expect(FORBIDDEN, () -> service.changeExpiration(OTHER, list.id(), null));
        expect(FORBIDDEN, () -> service.inviteOwner(OTHER, list.id()));
    }

    @Test
    @DisplayName("Просмотр общей ссылки не требует регистрации и не раскрывает владельцев")
    void sharedLinkIsPublicButDoesNotExposeOwnerIds() {
        ListView list = service.create(OWNER, request("Друзьям", null, null));
        String token = service.share(OWNER, list.id());
        ListView shared = service.readShared(token);

        assertEquals(list.id(), shared.id());
        assertTrue(shared.owners().isEmpty());
    }

    @Test
    @DisplayName("Приглашённый совладелец получает список и право добавлять желания")
    void invitedOwnerCanManageSameList() {
        ListView list = service.create(OWNER, request("Общий", null, null));
        Invitation invite = service.inviteOwner(OWNER, list.id());
        service.acceptOwner(OTHER, invite.token());

        assertEquals(Set.of(OWNER, OTHER), service.readAsOwner(OTHER, list.id()).owners());
        assertEquals(list.id(), service.owned(OTHER, 0, 20).items().getFirst().id());
        assertNotNull(service.addText(OTHER, list.id(), "Общее желание").id());
    }

    @Test
    @DisplayName("Одно приглашение нельзя принять дважды")
    void ownerInvitationIsSingleUse() {
        ListView list = service.create(OWNER, request("Общий", null, null));
        Invitation invite = service.inviteOwner(OWNER, list.id());
        service.acceptOwner(OTHER, invite.token());

        expect(ALREADY_USED, () -> service.acceptOwner(UUID.randomUUID(), invite.token()));
    }

    @Test
    @DisplayName("Публичная ссылка и приглашение совладельца не взаимозаменяемы")
    void publicLinkCannotGrantOwnership() {
        ListView list = service.create(OWNER, request("Общий", null, null));
        String share = service.share(OWNER, list.id());
        Invitation invitation = service.inviteOwner(OWNER, list.id());

        assertNotEquals(share, invitation.token());
        expect(NOT_FOUND, () -> service.acceptOwner(OTHER, share));
        expect(NOT_FOUND, () -> service.readShared(invitation.token()));
        assertEquals(Set.of(OWNER), service.readAsOwner(OWNER, list.id()).owners());
    }

    @Test
    @DisplayName("Приглашение владельца истекает ровно через 24 часа")
    void invitationExpiresAfterOneDay() {
        ListView list = service.create(OWNER, request("Общий", null, null));
        Invitation invite = service.inviteOwner(OWNER, list.id());
        clock.advance(Duration.ofHours(24));

        expect(EXPIRED, () -> service.acceptOwner(OTHER, invite.token()));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n\t"})
    @DisplayName("Пустое название списка недопустимо")
    void blankTitleIsRejected(String title) {
        expect(VALIDATION, () -> service.create(OWNER, request(title, null, null)));
    }

    @Test
    @DisplayName("Пагинация отвергает отрицательную страницу, нулевой и слишком большой размер")
    void invalidPaginationIsRejected() {
        expect(VALIDATION, () -> service.owned(OWNER, -1, 20));
        expect(VALIDATION, () -> service.owned(OWNER, 0, 0));
        expect(VALIDATION, () -> service.owned(OWNER, 0, 101));
    }

    private CreateList request(String title, String occasion, String expiresOn) {
        return new CreateList(
                title,
                occasion == null ? null : LocalDate.parse(occasion),
                expiresOn == null ? null : LocalDate.parse(expiresOn),
                MOSCOW
        );
    }
}
