package ru.wishlist.contract;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.ContractSupport.expect;
import static ru.wishlist.contract.DomainException.Code.*;
import static ru.wishlist.contract.WishlistService.*;

@DisplayName("Общая ссылка на списки, бюджет подарка, друзья и два владельца")
class SharingPriceAndFriendsContractTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID friend = UUID.randomUUID();
    private final UUID stranger = UUID.randomUUID();
    private final ContractSupport.MutableClock clock =
            new ContractSupport.MutableClock("2030-01-10T12:00:00Z");
    private WishlistService service;

    @BeforeEach
    void setUp() {
        service = ContractSupport.factory().wishlists(clock);
    }

    @Test
    @DisplayName("Одна общая ссылка открывает все активные списки, не затрагивая другого владельца")
    void profileLinkContainsAllActiveOwnedLists() {
        UUID first = create(owner, null);
        UUID second = create(owner, null);
        create(stranger, null);
        String profile = service.shareProfile(owner);

        Page<SharedList> result = service.readProfile(profile, 0, 20);

        assertEquals(2, result.total());
        assertEquals(Set.of(first, second), result.items().stream().map(item -> item.list().id())
                .collect(java.util.stream.Collectors.toSet()));
        for (SharedList item : result.items()) {
            assertTrue(item.list().owners().isEmpty());
            assertEquals(item.list().id(), service.readShared(item.shareToken()).id());
        }
    }

    @Test
    @DisplayName("Ссылка профиля остаётся прежней и показывает новые списки без повторной отправки")
    void profileLinkIncludesFutureLists() {
        String profile = service.shareProfile(owner);
        assertTrue(service.readProfile(profile, 0, 20).items().isEmpty());
        UUID list = create(owner, null);

        assertEquals(profile, service.shareProfile(owner));
        assertEquals(list, service.readProfile(profile, 0, 20).items().getFirst().list().id());
    }

    @Test
    @DisplayName("Архивные списки исчезают из публичного профиля, оставаясь у владельца")
    void archivedListsAreExcludedFromProfile() {
        create(owner, LocalDate.parse("2030-01-10"));
        UUID permanent = create(owner, null);
        String profile = service.shareProfile(owner);
        clock.set("2030-01-10T21:00:00Z");

        assertEquals(1, service.readProfile(profile, 0, 20).total());
        assertEquals(permanent, service.readProfile(profile, 0, 20).items().getFirst().list().id());
        assertEquals(2, service.owned(owner, 0, 20).total());
    }

    @Test
    @DisplayName("Совместный список появляется в общей ссылке обоих владельцев")
    void coOwnedListAppearsInBothProfiles() {
        UUID list = create(owner, null);
        Invitation invite = service.inviteOwner(owner, list);
        service.acceptOwner(friend, invite.token());

        assertEquals(list, service.readProfile(service.shareProfile(owner), 0, 20).items().getFirst().list().id());
        assertEquals(list, service.readProfile(service.shareProfile(friend), 0, 20).items().getFirst().list().id());
    }

    @Test
    @DisplayName("Ссылки на профиль, один список, дружбу и владение не взаимозаменяемы")
    void tokensHaveSeparatePurposes() {
        UUID list = create(owner, null);
        String single = service.share(owner, list);
        String profile = service.shareProfile(owner);
        String friendship = service.inviteFriend(owner).token();
        String ownership = service.inviteOwner(owner, list).token();

        assertEquals(4, Set.of(single, profile, friendship, ownership).size());
        expect(NOT_FOUND, () -> service.readShared(profile));
        expect(NOT_FOUND, () -> service.readProfile(single, 0, 20));
        expect(NOT_FOUND, () -> service.acceptFriend(friend, single));
        expect(NOT_FOUND, () -> service.acceptOwner(friend, friendship));
        expect(NOT_FOUND, () -> service.readShared(ownership));
    }

    @Test
    @DisplayName("Границы бюджета включительны, цены считаются десятичными рублями")
    void priceRangeIsInclusiveForTextAndProducts() {
        UUID list = create(owner, null);
        service.addText(owner, list, "Недорого", money("99.99"));
        TextWish low = service.addText(owner, list, "Нижняя граница", money("100"));
        ProductWish high = service.addProduct(
                owner, list, "Верхняя граница", URI.create("https://ozon.ru/product/1/"), money("200.00")
        );
        service.addText(owner, list, "Дороже", money("200.01"));
        service.addText(owner, list, "Без цены");

        Contents result = service.sharedContents(
                service.share(owner, list), new PriceFilter(money("100"), money("200"), false)
        );

        assertEquals(List.of(low), result.textWishes());
        assertEquals(List.of(high), result.marketplaceGroups().get(Marketplace.OZON));
        assertEquals(money("100.00"), low.price());
    }

    @Test
    @DisplayName("Гость может отдельно включать пожелания без указанной цены")
    void unpricedWishesAreExplicitlyIncludedOrExcluded() {
        UUID list = create(owner, null);
        TextWish unpriced = service.addText(owner, list, "Обнять");
        service.addText(owner, list, "Дорого", money("1000"));
        String share = service.share(owner, list);

        assertEquals(List.of(unpriced), service.sharedContents(
                share, new PriceFilter(null, money("100"), true)
        ).textWishes());
        assertTrue(service.sharedContents(
                share, new PriceFilter(null, money("100"), false)
        ).textWishes().isEmpty());
    }

    @Test
    @DisplayName("Бесплатное пожелание отличается от пожелания без цены")
    void zeroPriceIsNotUnknownPrice() {
        UUID list = create(owner, null);
        TextWish free = service.addText(owner, list, "Прогулка вместе", BigDecimal.ZERO);
        service.addText(owner, list, "Путешествие");
        String share = service.share(owner, list);

        assertEquals(List.of(free), service.sharedContents(
                share, new PriceFilter(BigDecimal.ZERO, BigDecimal.ZERO, false)
        ).textWishes());
    }

    @Test
    @DisplayName("Фильтр маркетплейса и фильтр цены работают одновременно")
    void marketplaceAndBudgetFiltersCompose() {
        UUID list = create(owner, null);
        ProductWish affordable = service.addProduct(
                owner, list, "Книга", URI.create("https://ozon.ru/product/1/"), money("500")
        );
        service.addProduct(owner, list, "Ноутбук", URI.create("https://ozon.ru/product/2/"), money("90000"));
        service.addProduct(owner, list, "Плед", URI.create("https://wildberries.ru/catalog/1"), money("500"));

        assertEquals(List.of(affordable), service.productsFor(
                service.share(owner, list), Marketplace.OZON, new PriceFilter(null, money("1000"), false)
        ));
    }

    @Test
    @DisplayName("Отрицательные цены, лишние копейки и перевёрнутый диапазон отклоняются")
    void invalidMoneyDoesNotCreateWishes() {
        UUID list = create(owner, null);
        String share = service.share(owner, list);

        expect(VALIDATION, () -> service.addText(owner, list, "Цена", money("-1")));
        expect(VALIDATION, () -> service.addText(owner, list, "Цена", money("1.001")));
        expect(VALIDATION, () -> service.sharedContents(share, new PriceFilter(money("200"), money("100"), false)));
        expect(VALIDATION, () -> service.sharedContents(share, new PriceFilter(null, money("-1"), true)));
        assertTrue(service.ownerContents(owner, list).textWishes().isEmpty());
    }

    @Test
    @DisplayName("Дружба становится взаимной только после принятия специальной ссылки")
    void friendshipNeedsExplicitAcceptance() {
        Invitation invitation = service.inviteFriend(owner);
        assertTrue(service.friends(owner).isEmpty());
        assertTrue(service.friends(friend).isEmpty());

        service.acceptFriend(friend, invitation.token());

        assertEquals(Set.of(friend), service.friends(owner));
        assertEquals(Set.of(owner), service.friends(friend));
    }

    @Test
    @DisplayName("Ссылка дружбы одноразовая и не принимается анонимным гостем")
    void friendshipRequiresRegisteredPrincipalAndSingleUseLink() {
        Invitation invitation = service.inviteFriend(owner);
        expect(FORBIDDEN, () -> service.acceptFriend(null, invitation.token()));
        service.acceptFriend(friend, invitation.token());

        expect(ALREADY_USED, () -> service.acceptFriend(stranger, invitation.token()));
        assertTrue(service.friends(stranger).isEmpty());
    }

    @Test
    @DisplayName("Ссылку дружбы нельзя принять самому, а спустя сутки — никому")
    void friendInvitationCannotBeSelfAcceptedOrUsedAfterExpiry() {
        Invitation invitation = service.inviteFriend(owner);
        expect(SELF_INVITATION, () -> service.acceptFriend(owner, invitation.token()));
        clock.advance(Duration.ofHours(24));

        expect(EXPIRED, () -> service.acceptFriend(friend, invitation.token()));
        assertTrue(service.friends(owner).isEmpty());
    }

    @Test
    @DisplayName("Принятие дружбы не даёт прав редактировать чужие списки")
    void friendsDoNotAutomaticallyBecomeOwners() {
        UUID list = create(owner, null);
        makeFriends(owner, friend);

        expect(FORBIDDEN, () -> service.addText(friend, list, "Не моё"));
        assertEquals(0, service.owned(friend, 0, 20).total());
    }

    @Test
    @DisplayName("Владелец отдельно добавляет друга вторым владельцем одного выбранного списка")
    void friendCanBeAddedToOnlyOneSelectedList() {
        UUID shared = create(owner, null);
        UUID privateList = create(owner, null);
        makeFriends(owner, friend);

        service.addFriendAsOwner(owner, shared, friend);
        service.addFriendAsOwner(owner, shared, friend);

        assertEquals(Set.of(owner, friend), service.readAsOwner(friend, shared).owners());
        assertNotNull(service.addText(friend, shared, "Общее желание"));
        expect(FORBIDDEN, () -> service.addText(friend, privateList, "Чужой список"));
        assertEquals(1, service.owned(friend, 0, 20).total());
    }

    @Test
    @DisplayName("Нельзя добавить второго владельца по произвольному ID без дружбы")
    void nonFriendCannotBeAddedDirectly() {
        UUID list = create(owner, null);

        expect(NOT_FRIEND, () -> service.addFriendAsOwner(owner, list, stranger));
        expect(FORBIDDEN, () -> service.addFriendAsOwner(stranger, list, friend));
    }

    @Test
    @DisplayName("Максимум два владельца, третьего нельзя добавить даже из друзей")
    void thirdOwnerIsRejected() {
        UUID list = create(owner, null);
        makeFriends(owner, friend);
        makeFriends(owner, stranger);
        service.addFriendAsOwner(owner, list, friend);

        expect(OWNER_LIMIT, () -> service.addFriendAsOwner(owner, list, stranger));
        expect(OWNER_LIMIT, () -> service.inviteOwner(friend, list));
        assertEquals(Set.of(owner, friend), service.readAsOwner(owner, list).owners());
    }

    @Test
    @DisplayName("Ранее выданное приглашение не позволяет добавить третьего владельца")
    void outstandingOwnerInvitationCannotBypassCapacity() {
        UUID list = create(owner, null);
        Invitation first = service.inviteOwner(owner, list);
        Invitation second = service.inviteOwner(owner, list);
        service.acceptOwner(friend, first.token());

        expect(OWNER_LIMIT, () -> service.acceptOwner(stranger, second.token()));
    }

    @Test
    @DisplayName("Гость без аккаунта не может создать список, общую ссылку профиля или приглашение")
    void registeredAccountIsRequiredForOwnershipFeatures() {
        expect(FORBIDDEN, () -> create(null, null));
        expect(FORBIDDEN, () -> service.shareProfile(null));
        expect(FORBIDDEN, () -> service.inviteFriend(null));
    }

    private UUID create(UUID actor, LocalDate expiresOn) {
        return service.create(actor, new CreateList(
                "Подарки", null, expiresOn, ZoneId.of("Europe/Moscow")
        )).id();
    }

    private void makeFriends(UUID sender, UUID recipient) {
        service.acceptFriend(recipient, service.inviteFriend(sender).token());
    }

    private BigDecimal money(String value) {
        return new BigDecimal(value);
    }
}
