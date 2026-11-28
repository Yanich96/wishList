package ru.wishlist.contract;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface WishlistService {
    enum State { ACTIVE, ARCHIVED }

    enum Marketplace { OZON, WILDBERRIES, YANDEX_MARKET, ALIEXPRESS, OTHER }

    record CreateList(String title, LocalDate occasionDate, LocalDate expiresOn, ZoneId zone) {}

    record ListView(
            UUID id,
            String title,
            LocalDate occasionDate,
            LocalDate expiresOn,
            ZoneId zone,
            State state,
            Set<UUID> owners
    ) {}

    // Prices are optional, in RUB, inclusive at both ends of a filter.
    record TextWish(UUID id, String text, BigDecimal price) {}

    record ProductWish(UUID id, String title, URI url, Marketplace marketplace, BigDecimal price) {}

    record PriceFilter(BigDecimal minimum, BigDecimal maximum, boolean includeUnpriced) {
        public static PriceFilter all() {
            return new PriceFilter(null, null, true);
        }
    }

    record Contents(List<TextWish> textWishes, Map<Marketplace, List<ProductWish>> marketplaceGroups) {}

    record Page<T>(List<T> items, long total, int page, int size) {}

    record SharedList(ListView list, String shareToken) {}

    record Invitation(String token) {}

    // The bearer token belongs in a server session / HttpOnly cookie, never a URL.
    record GuestSession(String token, String displayName) {}

    record ReservedWish(UUID id, UUID listId, String description, URI url, BigDecimal price) {}

    record ReservationView(UUID itemId, boolean reserved) {}

    ListView create(UUID actor, CreateList request);

    ListView readAsOwner(UUID actor, UUID listId);

    Page<ListView> owned(UUID actor, int page, int size);

    void changeExpiration(UUID actor, UUID listId, LocalDate expiresOn);

    String share(UUID actor, UUID listId);

    ListView readShared(String shareToken);

    String shareProfile(UUID actor);

    Page<SharedList> readProfile(String profileToken, int page, int size);

    default TextWish addText(UUID actor, UUID listId, String text) {
        return addText(actor, listId, text, null);
    }

    TextWish addText(UUID actor, UUID listId, String text, BigDecimal price);

    default ProductWish addProduct(UUID actor, UUID listId, String title, URI url) {
        return addProduct(actor, listId, title, url, null);
    }

    ProductWish addProduct(UUID actor, UUID listId, String title, URI url, BigDecimal price);

    default Contents sharedContents(String shareToken) {
        return sharedContents(shareToken, PriceFilter.all());
    }

    Contents sharedContents(String shareToken, PriceFilter filter);

    Contents ownerContents(UUID actor, UUID listId);

    default List<ProductWish> productsFor(String shareToken, Marketplace marketplace) {
        return productsFor(shareToken, marketplace, PriceFilter.all());
    }

    List<ProductWish> productsFor(String shareToken, Marketplace marketplace, PriceFilter filter);

    Invitation inviteOwner(UUID actor, UUID listId);

    void acceptOwner(UUID actor, String invitationToken);

    Invitation inviteFriend(UUID actor);

    void acceptFriend(UUID actor, String invitationToken);

    Set<UUID> friends(UUID actor);

    void addFriendAsOwner(UUID actor, UUID listId, UUID friend);

    void removeItem(UUID actor, UUID listId, UUID itemId);

    GuestSession openGuest(String displayName, UUID authenticatedAccount);

    void reserve(String guestToken, String shareToken, UUID itemId);

    void cancelReservation(String guestToken, String shareToken, UUID itemId);

    int activeReservationCount(String guestToken, String shareToken);

    List<ReservedWish> myReservations(String guestToken, String shareToken);

    List<ReservationView> ownerReservations(UUID actor, UUID listId);
}
