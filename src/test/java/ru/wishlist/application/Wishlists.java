package ru.wishlist.application;

import java.math.BigDecimal;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.WishlistService;

import static ru.wishlist.contract.DomainException.Code.*;

/** In-memory application service. Public operations are atomic within one instance. */
public final class Wishlists implements WishlistService {
    private static final int GUEST_LIMIT_PER_LIST = 3;
    private static final int MAX_OWNERS = 2;

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<UUID, StoredList> lists = new LinkedHashMap<>();
    private final Map<String, UUID> publicLinks = new HashMap<>();
    private final Map<String, UUID> profiles = new HashMap<>();
    private final Map<String, OwnerInvitation> ownerInvitations = new HashMap<>();
    private final Map<String, FriendInvitation> friendInvitations = new HashMap<>();
    private final Map<UUID, Set<UUID>> friendships = new HashMap<>();
    private final Map<String, Guest> guests = new HashMap<>();

    public Wishlists(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized ListView create(UUID actor, CreateList request) {
        authenticated(actor);
        if (request == null || request.zone() == null) {
            throw new DomainException(VALIDATION);
        }
        String title = text(request.title(), 120);
        validateExpiration(request.expiresOn(), request.zone());
        StoredList list = new StoredList(UUID.randomUUID(), title, request, actor);
        lists.put(list.id, list);
        return ownerView(list);
    }

    @Override
    public synchronized ListView readAsOwner(UUID actor, UUID listId) {
        return ownerView(ownedList(actor, listId));
    }

    @Override
    public synchronized Page<ListView> owned(UUID actor, int page, int size) {
        authenticated(actor);
        validatePage(page, size);
        List<ListView> result = lists.values().stream()
                .filter(list -> list.owners.contains(actor))
                .map(this::ownerView)
                .toList();
        return page(result, page, size);
    }

    @Override
    public synchronized void changeExpiration(UUID actor, UUID listId, LocalDate expiresOn) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        validateExpiration(expiresOn, list.request.zone());
        list.expiresOn = expiresOn;
    }

    @Override
    public synchronized String share(UUID actor, UUID listId) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        return publicToken(list);
    }

    @Override
    public synchronized ListView readShared(String shareToken) {
        return publicView(sharedList(shareToken));
    }

    @Override
    public synchronized String shareProfile(UUID actor) {
        authenticated(actor);
        for (var entry : profiles.entrySet()) {
            if (entry.getValue().equals(actor)) {
                return entry.getKey();
            }
        }
        String token = token();
        profiles.put(token, actor);
        return token;
    }

    @Override
    public synchronized Page<SharedList> readProfile(String profileToken, int page, int size) {
        validatePage(page, size);
        UUID actor = profiles.get(profileToken);
        if (actor == null) {
            throw new DomainException(NOT_FOUND);
        }
        List<SharedList> result = lists.values().stream()
                .filter(list -> list.owners.contains(actor) && active(list))
                .map(list -> new SharedList(publicView(list), publicToken(list)))
                .toList();
        return page(result, page, size);
    }

    @Override
    public synchronized TextWish addText(UUID actor, UUID listId, String value, BigDecimal price) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        String description = text(value, 5000);
        BigDecimal amount = price(price);
        Item item = new Item(UUID.randomUUID(), description, null, null, amount);
        list.items.put(item.id, item);
        return textView(item);
    }

    @Override
    public synchronized ProductWish addProduct(
            UUID actor, UUID listId, String title, URI url, BigDecimal price
    ) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        String description = text(title, 160);
        validateUrl(url);
        Item item = new Item(UUID.randomUUID(), description, url, marketplace(url), price(price));
        list.items.put(item.id, item);
        return productView(item);
    }

    @Override
    public synchronized Contents sharedContents(String shareToken, PriceFilter filter) {
        Predicate<Item> matches = filter(filter);
        return contents(sharedList(shareToken), item -> item.guestToken == null && matches.test(item));
    }

    @Override
    public synchronized Contents ownerContents(UUID actor, UUID listId) {
        return contents(ownedList(actor, listId), item -> true);
    }

    @Override
    public synchronized List<ProductWish> productsFor(
            String shareToken, Marketplace marketplace, PriceFilter filter
    ) {
        if (marketplace == null) {
            throw new DomainException(VALIDATION);
        }
        return sharedContents(shareToken, filter).marketplaceGroups().getOrDefault(marketplace, List.of());
    }

    @Override
    public synchronized Invitation inviteOwner(UUID actor, UUID listId) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        checkOwnerCapacity(list);
        String token = token();
        ownerInvitations.put(token, new OwnerInvitation(listId, clock.instant().plusSeconds(86400)));
        return new Invitation(token);
    }

    @Override
    public synchronized void acceptOwner(UUID actor, String invitationToken) {
        authenticated(actor);
        OwnerInvitation invitation = ownerInvitations.get(invitationToken);
        if (invitation == null) {
            throw new DomainException(NOT_FOUND);
        }
        usable(invitation.used, invitation.expiresAt);
        StoredList list = list(invitation.listId);
        editable(list);
        if (list.owners.contains(actor)) {
            throw new DomainException(SELF_INVITATION);
        }
        checkOwnerCapacity(list);
        rejectOwnReservations(actor, list);
        list.owners.add(actor);
        invitation.used = true;
    }

    @Override
    public synchronized Invitation inviteFriend(UUID actor) {
        authenticated(actor);
        String token = token();
        friendInvitations.put(token, new FriendInvitation(actor, clock.instant().plusSeconds(86400)));
        return new Invitation(token);
    }

    @Override
    public synchronized void acceptFriend(UUID actor, String invitationToken) {
        authenticated(actor);
        FriendInvitation invitation = friendInvitations.get(invitationToken);
        if (invitation == null) {
            throw new DomainException(NOT_FOUND);
        }
        usable(invitation.used, invitation.expiresAt);
        if (actor.equals(invitation.sender)) {
            throw new DomainException(SELF_INVITATION);
        }
        friendships.computeIfAbsent(actor, ignored -> new HashSet<>()).add(invitation.sender);
        friendships.computeIfAbsent(invitation.sender, ignored -> new HashSet<>()).add(actor);
        invitation.used = true;
    }

    @Override
    public synchronized Set<UUID> friends(UUID actor) {
        authenticated(actor);
        return Set.copyOf(friendships.getOrDefault(actor, Set.of()));
    }

    @Override
    public synchronized void addFriendAsOwner(UUID actor, UUID listId, UUID friend) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        if (list.owners.contains(friend)) {
            return;
        }
        if (!friendships.getOrDefault(actor, Set.of()).contains(friend)) {
            throw new DomainException(NOT_FRIEND);
        }
        checkOwnerCapacity(list);
        rejectOwnReservations(friend, list);
        list.owners.add(friend);
    }

    @Override
    public synchronized void removeItem(UUID actor, UUID listId, UUID itemId) {
        StoredList list = ownedList(actor, listId);
        editable(list);
        Item item = item(list, itemId);
        if (item.guestToken != null) {
            throw new DomainException(RESERVED_ITEM);
        }
        list.items.remove(itemId);
    }

    @Override
    public synchronized GuestSession openGuest(String displayName, UUID authenticatedAccount) {
        String name = text(displayName, 80);
        String token = token();
        guests.put(token, new Guest(name, authenticatedAccount));
        return new GuestSession(token, name);
    }

    @Override
    public synchronized void reserve(String guestToken, String shareToken, UUID itemId) {
        Guest guest = guest(guestToken);
        StoredList list = sharedList(shareToken);
        if (guest.account != null && list.owners.contains(guest.account)) {
            throw new DomainException(OWN_LIST);
        }
        Item item = item(list, itemId);
        if (guestToken.equals(item.guestToken)) {
            return;
        }
        if (item.guestToken != null) {
            throw new DomainException(ALREADY_RESERVED);
        }
        if (reservedBy(list, guestToken).size() >= GUEST_LIMIT_PER_LIST) {
            throw new DomainException(RESERVATION_LIMIT);
        }
        item.guestToken = guestToken;
    }

    @Override
    public synchronized void cancelReservation(String guestToken, String shareToken, UUID itemId) {
        guest(guestToken);
        StoredList list = sharedList(shareToken);
        Item item = item(list, itemId);
        if (item.guestToken == null) {
            return;
        }
        if (!guestToken.equals(item.guestToken)) {
            throw new DomainException(FORBIDDEN);
        }
        item.guestToken = null;
    }

    @Override
    public synchronized int activeReservationCount(String guestToken, String shareToken) {
        guest(guestToken);
        return reservedBy(sharedList(shareToken), guestToken).size();
    }

    @Override
    public synchronized List<ReservedWish> myReservations(String guestToken, String shareToken) {
        guest(guestToken);
        StoredList list = sharedList(shareToken);
        return reservedBy(list, guestToken).stream()
                .map(item -> new ReservedWish(item.id, list.id, item.description, item.url, item.price))
                .toList();
    }

    @Override
    public synchronized List<ReservationView> ownerReservations(UUID actor, UUID listId) {
        return ownedList(actor, listId).items.values().stream()
                .map(item -> new ReservationView(item.id, item.guestToken != null))
                .toList();
    }

    private StoredList list(UUID id) {
        StoredList list = lists.get(id);
        if (list == null) {
            throw new DomainException(NOT_FOUND);
        }
        return list;
    }

    private StoredList ownedList(UUID actor, UUID listId) {
        authenticated(actor);
        StoredList list = list(listId);
        if (!list.owners.contains(actor)) {
            throw new DomainException(FORBIDDEN);
        }
        return list;
    }

    private StoredList sharedList(String token) {
        UUID id = publicLinks.get(token);
        if (id == null) {
            throw new DomainException(NOT_FOUND);
        }
        StoredList list = list(id);
        if (!active(list)) {
            throw new DomainException(EXPIRED);
        }
        return list;
    }

    private Guest guest(String token) {
        Guest guest = guests.get(token);
        if (guest == null) {
            throw new DomainException(FORBIDDEN);
        }
        return guest;
    }

    private Item item(StoredList list, UUID id) {
        Item item = list.items.get(id);
        if (item == null) {
            throw new DomainException(NOT_FOUND);
        }
        return item;
    }

    private boolean active(StoredList list) {
        return list.expiresOn == null || clock.instant().isBefore(
                list.expiresOn.plusDays(1).atStartOfDay(list.request.zone()).toInstant()
        );
    }

    private void editable(StoredList list) {
        if (!active(list)) {
            throw new DomainException(ARCHIVED);
        }
    }

    private void authenticated(UUID actor) {
        if (actor == null) {
            throw new DomainException(FORBIDDEN);
        }
    }

    private void validateExpiration(LocalDate date, java.time.ZoneId zone) {
        if (date != null && (date.isBefore(LocalDate.now(clock.withZone(zone)))
                || date.equals(LocalDate.MAX))) {
            throw new DomainException(VALIDATION);
        }
    }

    private String text(String value, int maximum) {
        if (value == null || value.isBlank() || value.strip().length() > maximum) {
            throw new DomainException(VALIDATION);
        }
        return value.strip();
    }

    private BigDecimal price(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.signum() < 0 || value.stripTrailingZeros().scale() > 2
                || value.compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw new DomainException(VALIDATION);
        }
        return value.setScale(2);
    }

    private Predicate<Item> filter(PriceFilter filter) {
        if (filter == null) {
            throw new DomainException(VALIDATION);
        }
        BigDecimal min = price(filter.minimum());
        BigDecimal max = price(filter.maximum());
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw new DomainException(VALIDATION);
        }
        return item -> item.price == null ? filter.includeUnpriced()
                : (min == null || item.price.compareTo(min) >= 0)
                && (max == null || item.price.compareTo(max) <= 0);
    }

    private void validateUrl(URI url) {
        if (url == null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getUserInfo() != null || url.toString().length() > 2048) {
            throw new DomainException(VALIDATION);
        }
    }

    private Marketplace marketplace(URI url) {
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) {
            host = host.substring(4);
        }
        return switch (host) {
            case "ozon.ru" -> Marketplace.OZON;
            case "wildberries.ru" -> Marketplace.WILDBERRIES;
            case "market.yandex.ru" -> Marketplace.YANDEX_MARKET;
            case "aliexpress.ru", "aliexpress.com" -> Marketplace.ALIEXPRESS;
            default -> Marketplace.OTHER;
        };
    }

    private Contents contents(StoredList list, Predicate<Item> include) {
        List<TextWish> text = new ArrayList<>();
        Map<Marketplace, List<ProductWish>> groups = new LinkedHashMap<>();
        for (Item item : list.items.values()) {
            if (item.url == null && include.test(item)) {
                text.add(textView(item));
            }
        }
        for (Marketplace marketplace : Marketplace.values()) {
            List<ProductWish> products = list.items.values().stream()
                    .filter(item -> item.marketplace == marketplace && include.test(item))
                    .map(this::productView)
                    .toList();
            if (!products.isEmpty()) {
                groups.put(marketplace, products);
            }
        }
        return new Contents(List.copyOf(text), Collections.unmodifiableMap(groups));
    }

    private TextWish textView(Item item) {
        return new TextWish(item.id, item.description, item.price);
    }

    private ProductWish productView(Item item) {
        return new ProductWish(item.id, item.description, item.url, item.marketplace, item.price);
    }

    private ListView ownerView(StoredList list) {
        return view(list, Set.copyOf(list.owners));
    }

    private ListView publicView(StoredList list) {
        return view(list, Set.of());
    }

    private ListView view(StoredList list, Set<UUID> owners) {
        return new ListView(
                list.id, list.title, list.request.occasionDate(), list.expiresOn, list.request.zone(),
                active(list) ? State.ACTIVE : State.ARCHIVED, owners
        );
    }

    private String publicToken(StoredList list) {
        for (var link : publicLinks.entrySet()) {
            if (link.getValue().equals(list.id)) {
                return link.getKey();
            }
        }
        String token = token();
        publicLinks.put(token, list.id);
        return token;
    }

    private void checkOwnerCapacity(StoredList list) {
        if (list.owners.size() >= MAX_OWNERS) {
            throw new DomainException(OWNER_LIMIT);
        }
    }

    private void rejectOwnReservations(UUID actor, StoredList list) {
        boolean reserved = list.items.values().stream()
                .filter(item -> item.guestToken != null)
                .map(item -> guests.get(item.guestToken))
                .anyMatch(guest -> actor.equals(guest.account));
        if (reserved) {
            throw new DomainException(RESERVED_ITEM);
        }
    }

    private List<Item> reservedBy(StoredList list, String guestToken) {
        return list.items.values().stream().filter(item -> guestToken.equals(item.guestToken)).toList();
    }

    private void usable(boolean used, Instant expiresAt) {
        if (used) {
            throw new DomainException(ALREADY_USED);
        }
        if (!clock.instant().isBefore(expiresAt)) {
            throw new DomainException(EXPIRED);
        }
    }

    private void validatePage(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new DomainException(VALIDATION);
        }
    }

    private <T> Page<T> page(List<T> values, int page, int size) {
        long offset = (long) page * size;
        List<T> items = offset >= values.size() ? List.of()
                : List.copyOf(values.subList((int) offset, (int) Math.min(offset + size, values.size())));
        return new Page<>(items, values.size(), page, size);
    }

    private String token() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static final class StoredList {
        private final UUID id;
        private final String title;
        private final CreateList request;
        private LocalDate expiresOn;
        private final Set<UUID> owners = new LinkedHashSet<>();
        private final Map<UUID, Item> items = new LinkedHashMap<>();

        private StoredList(UUID id, String title, CreateList request, UUID owner) {
            this.id = id;
            this.title = title;
            this.request = request;
            this.expiresOn = request.expiresOn();
            owners.add(owner);
        }
    }

    private static final class Item {
        private final UUID id;
        private final String description;
        private final URI url;
        private final Marketplace marketplace;
        private final BigDecimal price;
        private String guestToken;

        private Item(UUID id, String description, URI url, Marketplace marketplace, BigDecimal price) {
            this.id = id;
            this.description = description;
            this.url = url;
            this.marketplace = marketplace;
            this.price = price;
        }
    }

    private record Guest(String name, UUID account) {}

    private static final class OwnerInvitation {
        private final UUID listId;
        private final Instant expiresAt;
        private boolean used;

        private OwnerInvitation(UUID listId, Instant expiresAt) {
            this.listId = listId;
            this.expiresAt = expiresAt;
        }
    }

    private static final class FriendInvitation {
        private final UUID sender;
        private final Instant expiresAt;
        private boolean used;

        private FriendInvitation(UUID sender, Instant expiresAt) {
            this.sender = sender;
            this.expiresAt = expiresAt;
        }
    }
}
