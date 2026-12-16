package ru.wishlist.persistence;

import java.math.BigDecimal;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.WishlistService;

import static ru.wishlist.contract.DomainException.Code.*;
import static ru.wishlist.persistence.Values.*;

public final class JdbcWishlists implements WishlistService {
    private final Database database;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public JdbcWishlists(Database database, Clock clock) {
        this.database = database;
        this.jdbc = database.jdbc;
        this.clock = clock;
    }

    @Override
    public ListView create(UUID actor, CreateList request) {
        return tx(() -> {
            authenticated(actor);
            if (request == null) {
                throw new DomainException(VALIDATION);
            }
            String title = text(request.title(), 120);
            expiration(request.expiresOn(), request.zone(), clock);
            expirationAfterOccasion(request.occasionDate(), request.expiresOn());
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO ws_list(id, title, occasion, expires_on, zone_id)
                    VALUES (?, ?, ?, ?, ?)
                    """, id(id), title, request.occasionDate(), request.expiresOn(), request.zone().getId());
            jdbc.update("INSERT INTO ws_owner(list_id, account_id) VALUES (?, ?)", id(id), id(actor));
            return view(list(id), true);
        });
    }

    @Override
    public ListView readAsOwner(UUID actor, UUID listId) {
        return tx(() -> view(ownedList(actor, listId), true));
    }

    @Override
    public Page<ListView> owned(UUID actor, int page, int size) {
        return tx(() -> {
            authenticated(actor);
            page(page, size);
            long total = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ws_owner WHERE account_id=?", Long.class, id(actor)
            );
            List<ListView> values = jdbc.query("""
                    SELECT l.* FROM ws_list l JOIN ws_owner o ON o.list_id=l.id
                    WHERE o.account_id=? ORDER BY l.sequence_id LIMIT ? OFFSET ?
                    """, this::listRow, id(actor), size, (long) page * size).stream()
                    .map(row -> view(row, true)).toList();
            return new Page<>(values, total, page, size);
        });
    }

    @Override
    public void changeExpiration(UUID actor, UUID listId, LocalDate expiresOn) {
        tx(() -> {
            ListRow list = ownedList(actor, listId);
            editable(list);
            expiration(expiresOn, list.zone(), clock);
            expirationAfterOccasion(list.occasion(), expiresOn);
            jdbc.update("UPDATE ws_list SET expires_on=? WHERE id=?", expiresOn, id(listId));
            return null;
        });
    }

    @Override
    public String share(UUID actor, UUID listId) {
        return tx(() -> {
            ListRow list = ownedList(actor, listId);
            editable(list);
            return publicToken(list);
        });
    }

    @Override
    public ListView readShared(String shareToken) {
        return tx(() -> view(sharedList(shareToken), false));
    }

    @Override
    public String shareProfile(UUID actor) {
        return tx(() -> {
            authenticated(actor);
            var existing = jdbc.queryForList(
                    "SELECT token FROM ws_profile WHERE account_id=?", String.class, id(actor)
            );
            if (!existing.isEmpty()) {
                return existing.getFirst();
            }
            String token = token();
            jdbc.update("INSERT INTO ws_profile(account_id, token) VALUES (?, ?)", id(actor), token);
            return token;
        });
    }

    @Override
    public Page<SharedList> readProfile(String profileToken, int page, int size) {
        return tx(() -> {
            page(page, size);
            var accounts = jdbc.queryForList(
                    "SELECT account_id FROM ws_profile WHERE token=?", String.class, profileToken
            );
            if (accounts.isEmpty()) {
                throw new DomainException(NOT_FOUND);
            }
            List<ListRow> active = jdbc.query("""
                    SELECT l.* FROM ws_list l JOIN ws_owner o ON o.list_id=l.id
                    WHERE o.account_id=? ORDER BY l.sequence_id
                    """, this::listRow, accounts.getFirst()).stream().filter(this::active).toList();
            long offset = (long) page * size;
            List<SharedList> values = offset >= active.size() ? List.of()
                    : active.subList((int) offset, (int) Math.min(offset + size, active.size())).stream()
                    .map(row -> new SharedList(view(row, false), publicToken(row))).toList();
            return new Page<>(values, active.size(), page, size);
        });
    }

    @Override
    public TextWish addText(UUID actor, UUID listId, String text, BigDecimal price) {
        return tx(() -> {
            editable(ownedList(actor, listId));
            UUID id = UUID.randomUUID();
            String description = text(text, 5000);
            BigDecimal amount = price(price);
            jdbc.update("""
                    INSERT INTO ws_wish(id, list_id, description, price) VALUES (?, ?, ?, ?)
                    """, id(id), id(listId), description, amount);
            return new TextWish(id, description, amount);
        });
    }

    @Override
    public ProductWish addProduct(UUID actor, UUID listId, String title, URI url, BigDecimal price) {
        return tx(() -> {
            editable(ownedList(actor, listId));
            UUID id = UUID.randomUUID();
            String description = text(title, 160);
            Marketplace marketplace = marketplace(url);
            BigDecimal amount = price(price);
            jdbc.update("""
                    INSERT INTO ws_wish(id, list_id, description, url, marketplace, price)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, id(id), id(listId), description, url.toString(), marketplace.name(), amount);
            return new ProductWish(id, description, url, marketplace, amount);
        });
    }

    @Override
    public Contents sharedContents(String shareToken, PriceFilter filter) {
        return tx(() -> contents(sharedList(shareToken), filter, true));
    }

    @Override
    public Contents ownerContents(UUID actor, UUID listId) {
        return tx(() -> contents(ownedList(actor, listId), PriceFilter.all(), false));
    }

    @Override
    public List<ProductWish> productsFor(String shareToken, Marketplace marketplace, PriceFilter filter) {
        if (marketplace == null) {
            throw new DomainException(VALIDATION);
        }
        return sharedContents(shareToken, filter).marketplaceGroups().getOrDefault(marketplace, List.of());
    }

    @Override
    public Invitation inviteOwner(UUID actor, UUID listId) {
        return inviteOwner(actor, listId, false);
    }

    public Invitation inviteOwner(UUID actor, UUID listId, boolean addAsFriend) {
        return tx(() -> {
            editable(ownedList(actor, listId));
            capacity(listId);
            Invitation result = invitation("OWNER", actor, listId);
            jdbc.update("UPDATE ws_invitation SET add_as_friend=? WHERE token=?", addAsFriend, result.token());
            return result;
        });
    }

    public record OwnerInvitationDetails(String listTitle, boolean addAsFriend) {}

    public OwnerInvitationDetails ownerInvitationDetails(UUID actor, String token) {
        return tx(() -> {
            authenticated(actor);
            Invite invitation = invite(token, "OWNER");
            return new OwnerInvitationDetails(list(invitation.listId()).title(), invitation.addAsFriend());
        });
    }

    @Override
    public void acceptOwner(UUID actor, String invitationToken) {
        tx(() -> {
            authenticated(actor);
            Invite invite = invite(invitationToken, "OWNER");
            ListRow list = list(invite.listId());
            editable(list);
            if (isOwner(actor, list.id())) {
                throw new DomainException(SELF_INVITATION);
            }
            capacity(list.id());
            rejectOwnReservations(actor, list.id());
            jdbc.update("INSERT INTO ws_owner(list_id, account_id) VALUES (?, ?)", id(list.id()), id(actor));
            if (invite.addAsFriend()) {
                addFriendship(actor, invite.sender());
            }
            consume(invitationToken);
            return null;
        });
    }

    @Override
    public Invitation inviteFriend(UUID actor) {
        return tx(() -> {
            authenticated(actor);
            return invitation("FRIEND", actor, null);
        });
    }

    @Override
    public void acceptFriend(UUID actor, String invitationToken) {
        tx(() -> {
            authenticated(actor);
            Invite invite = invite(invitationToken, "FRIEND");
            if (actor.equals(invite.sender())) {
                throw new DomainException(SELF_INVITATION);
            }
            addFriendship(actor, invite.sender());
            consume(invitationToken);
            return null;
        });
    }

    @Override
    public Set<UUID> friends(UUID actor) {
        return tx(() -> {
            authenticated(actor);
            return Set.copyOf(jdbc.queryForList(
                    "SELECT friend_id FROM ws_friend WHERE account_id=?", String.class, id(actor)
            ).stream().map(UUID::fromString).toList());
        });
    }

    @Override
    public void addFriendAsOwner(UUID actor, UUID listId, UUID friend) {
        tx(() -> {
            editable(ownedList(actor, listId));
            if (isOwner(friend, listId)) {
                return null;
            }
            if (!areFriends(actor, friend)) {
                throw new DomainException(NOT_FRIEND);
            }
            capacity(listId);
            rejectOwnReservations(friend, listId);
            jdbc.update("INSERT INTO ws_owner(list_id, account_id) VALUES (?, ?)", id(listId), id(friend));
            return null;
        });
    }

    @Override
    public void removeItem(UUID actor, UUID listId, UUID itemId) {
        tx(() -> {
            editable(ownedList(actor, listId));
            if (item(listId, itemId).guestHash() != null) {
                throw new DomainException(RESERVED_ITEM);
            }
            jdbc.update("DELETE FROM ws_wish WHERE id=? AND list_id=?", id(itemId), id(listId));
            return null;
        });
    }

    @Override
    public GuestSession openGuest(String displayName, UUID authenticatedAccount) {
        return tx(() -> {
            String name = text(displayName, 80);
            String token = token();
            jdbc.update("INSERT INTO ws_guest(token_hash, display_name, account_id) VALUES (?, ?, ?)",
                    tokenHash(token), name, id(authenticatedAccount));
            return new GuestSession(token, name);
        });
    }

    public GuestSession existingGuest(String guestToken) {
        return tx(() -> {
            guest(guestToken);
            String name = jdbc.queryForObject("SELECT display_name FROM ws_guest WHERE token_hash=?",
                    String.class, tokenHash(guestToken));
            return new GuestSession(guestToken, name);
        });
    }

    public void attachGuestAccount(String guestToken, UUID account) {
        tx(() -> {
            authenticated(account);
            Guest guest = guest(guestToken);
            // Signing in must not permit taking over a guest session linked to another account.
            if (guest.account() != null && !guest.account().equals(account)) {
                throw new DomainException(FORBIDDEN);
            }
            jdbc.update("UPDATE ws_guest SET account_id=? WHERE token_hash=?", id(account), tokenHash(guestToken));
            jdbc.update("""
                    UPDATE ws_wish SET guest_hash=NULL WHERE guest_hash=?
                    AND list_id IN (SELECT list_id FROM ws_owner WHERE account_id=?)
                    """, tokenHash(guestToken), id(account));
            return null;
        });
    }

    @Override
    public void reserve(String guestToken, String shareToken, UUID itemId) {
        tx(() -> {
            reserveItem(guest(guestToken), tokenHash(guestToken), sharedList(shareToken), itemId);
            return null;
        });
    }

    /** Telegram uses a persistent hashed guest identity; no bearer token is stored or sent in buttons. */
    public void reserveFromTelegram(UUID account, String shareToken, UUID itemId) {
        tx(() -> {
            reserveItem(new Guest(account), telegramGuestHash(account), sharedList(shareToken), itemId);
            return null;
        });
    }

    public void cancelFromTelegram(UUID account, String shareToken, UUID itemId) {
        tx(() -> {
            cancelItem(telegramGuestHash(account), sharedList(shareToken), itemId);
            return null;
        });
    }

    public List<ReservedWish> telegramReservations(UUID account, String shareToken) {
        return tx(() -> {
            String hash = telegramGuestHash(account);
            ListRow list = sharedList(shareToken);
            return jdbc.query("SELECT * FROM ws_wish WHERE list_id=? AND guest_hash=? ORDER BY sequence_id",
                    this::itemRow, id(list.id()), hash).stream()
                    .map(item -> new ReservedWish(item.id(), list.id(), item.description(), item.url(), item.price()))
                    .toList();
        });
    }

    private String telegramGuestHash(UUID account) {
        var accounts = jdbc.queryForList("SELECT login FROM ws_account WHERE id=?", String.class, id(account));
        if (accounts.isEmpty()) {
            throw new DomainException(FORBIDDEN);
        }
        var hashes = jdbc.queryForList("SELECT guest_hash FROM ws_telegram_guest WHERE account_id=?", String.class, id(account));
        if (!hashes.isEmpty()) {
            return hashes.getFirst();
        }
        String hash = tokenHash(token());
        jdbc.update("INSERT INTO ws_guest(token_hash,display_name,account_id) VALUES (?,?,?)", hash, accounts.getFirst(), id(account));
        jdbc.update("INSERT INTO ws_telegram_guest(account_id,guest_hash) VALUES (?,?)", id(account), hash);
        return hash;
    }

    private void reserveItem(Guest guest, String hash, ListRow list, UUID itemId) {
        if (guest.account() != null && isOwner(guest.account(), list.id())) {
            throw new DomainException(OWN_LIST);
        }
        Item item = item(list.id(), itemId);
        if (hash.equals(item.guestHash())) {
            return;
        }
        if (item.guestHash() != null) {
            throw new DomainException(ALREADY_RESERVED);
        }
        if (reservationCount(hash, list.id()) >= 3) {
            throw new DomainException(RESERVATION_LIMIT);
        }
        jdbc.update("UPDATE ws_wish SET guest_hash=? WHERE id=?", hash, id(itemId));
        var recipients = jdbc.query("""
                SELECT a.telegram_id FROM ws_owner o JOIN ws_account a ON a.id=o.account_id
                WHERE o.list_id=?
                """, (rs, number) -> rs.getLong("telegram_id"), id(list.id()));
        String notification = "В вишлисте «" + list.title() + "» забронировали подарок:\n"
                + TelegramOutbox.shorten(item.description(), 500)
                + "\n\nСтатусы всех подарков: /wishlists";
        for (long recipient : recipients) {
            TelegramOutbox.enqueue(database, clock, recipient, notification);
        }
    }

    @Override
    public void cancelReservation(String guestToken, String shareToken, UUID itemId) {
        tx(() -> {
            guest(guestToken);
            cancelItem(tokenHash(guestToken), sharedList(shareToken), itemId);
            return null;
        });
    }

    private void cancelItem(String hash, ListRow list, UUID itemId) {
        Item item = item(list.id(), itemId);
        if (item.guestHash() == null) {
            return;
        }
        if (!hash.equals(item.guestHash())) {
            throw new DomainException(FORBIDDEN);
        }
        jdbc.update("UPDATE ws_wish SET guest_hash=NULL WHERE id=?", id(itemId));
    }

    @Override
    public int activeReservationCount(String guestToken, String shareToken) {
        return tx(() -> {
            guest(guestToken);
            return reservationCount(tokenHash(guestToken), sharedList(shareToken).id());
        });
    }

    @Override
    public List<ReservedWish> myReservations(String guestToken, String shareToken) {
        return tx(() -> {
            guest(guestToken);
            ListRow list = sharedList(shareToken);
            return jdbc.query("SELECT * FROM ws_wish WHERE list_id=? AND guest_hash=? ORDER BY sequence_id",
                    this::itemRow, id(list.id()), tokenHash(guestToken)).stream()
                    .map(item -> new ReservedWish(item.id(), list.id(), item.description(), item.url(), item.price()))
                    .toList();
        });
    }

    @Override
    public List<ReservationView> ownerReservations(UUID actor, UUID listId) {
        return tx(() -> {
            ownedList(actor, listId);
            return items(listId).stream().map(item -> new ReservationView(item.id(), item.guestHash() != null)).toList();
        });
    }

    private Contents contents(ListRow list, PriceFilter filter, boolean publicOnly) {
        if (filter == null) {
            throw new DomainException(VALIDATION);
        }
        BigDecimal min = price(filter.minimum());
        BigDecimal max = price(filter.maximum());
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw new DomainException(VALIDATION);
        }
        List<Item> visible = items(list.id()).stream()
                .filter(item -> !publicOnly || item.guestHash() == null)
                .filter(item -> item.price() == null ? filter.includeUnpriced()
                        : (min == null || item.price().compareTo(min) >= 0)
                        && (max == null || item.price().compareTo(max) <= 0))
                .toList();
        List<TextWish> text = visible.stream().filter(item -> item.url() == null)
                .map(item -> new TextWish(item.id(), item.description(), item.price())).toList();
        Map<Marketplace, List<ProductWish>> groups = new LinkedHashMap<>();
        for (Marketplace marketplace : Marketplace.values()) {
            List<ProductWish> products = visible.stream().filter(item -> item.marketplace() == marketplace)
                    .map(item -> new ProductWish(item.id(), item.description(), item.url(), marketplace, item.price()))
                    .toList();
            if (!products.isEmpty()) {
                groups.put(marketplace, products);
            }
        }
        return new Contents(text, Collections.unmodifiableMap(groups));
    }

    private List<Item> items(UUID listId) {
        return jdbc.query("SELECT * FROM ws_wish WHERE list_id=? ORDER BY sequence_id", this::itemRow, id(listId));
    }

    private Item item(UUID listId, UUID itemId) {
        var rows = jdbc.query("SELECT * FROM ws_wish WHERE id=? AND list_id=?", this::itemRow, id(itemId), id(listId));
        if (rows.isEmpty()) {
            throw new DomainException(NOT_FOUND);
        }
        return rows.getFirst();
    }

    private ListRow list(UUID listId) {
        var rows = jdbc.query("SELECT * FROM ws_list WHERE id=?", this::listRow, id(listId));
        if (rows.isEmpty()) {
            throw new DomainException(NOT_FOUND);
        }
        return rows.getFirst();
    }

    private ListRow ownedList(UUID actor, UUID listId) {
        authenticated(actor);
        ListRow list = list(listId);
        if (!isOwner(actor, listId)) {
            throw new DomainException(FORBIDDEN);
        }
        return list;
    }

    private ListRow sharedList(String token) {
        var rows = jdbc.query("SELECT * FROM ws_list WHERE share_token=?", this::listRow, token);
        if (rows.isEmpty()) {
            throw new DomainException(NOT_FOUND);
        }
        ListRow list = rows.getFirst();
        if (!active(list)) {
            throw new DomainException(EXPIRED);
        }
        return list;
    }

    private boolean isOwner(UUID actor, UUID listId) {
        return actor != null && jdbc.queryForObject(
                "SELECT COUNT(*) FROM ws_owner WHERE list_id=? AND account_id=?",
                Integer.class, id(listId), id(actor)
        ) > 0;
    }

    private boolean areFriends(UUID actor, UUID friend) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ws_friend WHERE account_id=? AND friend_id=?",
                Integer.class, id(actor), id(friend)) > 0;
    }

    private Guest guest(String token) {
        var rows = jdbc.query("SELECT account_id FROM ws_guest WHERE token_hash=?", (rs, number) -> {
            String account = rs.getString("account_id");
            return new Guest(account == null ? null : UUID.fromString(account));
        }, tokenHash(token));
        if (rows.isEmpty()) {
            throw new DomainException(FORBIDDEN);
        }
        return rows.getFirst();
    }

    private boolean active(ListRow list) {
        return list.expiresOn() == null || clock.instant().isBefore(
                list.expiresOn().plusDays(1).atStartOfDay(list.zone()).toInstant()
        );
    }

    private void expirationAfterOccasion(LocalDate occasion, LocalDate expiresOn) {
        if (occasion != null && expiresOn != null && !expiresOn.isAfter(occasion)) {
            throw new DomainException(EXPIRATION_BEFORE_OCCASION);
        }
    }

    private void editable(ListRow list) {
        if (!active(list)) {
            throw new DomainException(ARCHIVED);
        }
    }

    private ListView view(ListRow list, boolean owner) {
        Set<UUID> owners = owner ? Set.copyOf(jdbc.queryForList(
                "SELECT account_id FROM ws_owner WHERE list_id=?", String.class, id(list.id())
        ).stream().map(UUID::fromString).toList()) : Set.of();
        return new ListView(list.id(), list.title(), list.occasion(), list.expiresOn(), list.zone(),
                active(list) ? State.ACTIVE : State.ARCHIVED, owners);
    }

    private String publicToken(ListRow list) {
        if (list.shareToken() != null) {
            return list.shareToken();
        }
        String token = token();
        jdbc.update("UPDATE ws_list SET share_token=? WHERE id=?", token, id(list.id()));
        return token;
    }

    private void addFriendship(UUID actor, UUID friend) {
        if (!areFriends(actor, friend)) {
            jdbc.update("INSERT INTO ws_friend(account_id, friend_id) VALUES (?, ?)", id(actor), id(friend));
            jdbc.update("INSERT INTO ws_friend(account_id, friend_id) VALUES (?, ?)", id(friend), id(actor));
        }
    }

    private Invitation invitation(String kind, UUID sender, UUID listId) {
        String token = token();
        jdbc.update("""
                INSERT INTO ws_invitation(token, kind, sender_id, list_id, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, token, kind, id(sender), id(listId), clock.instant().plusSeconds(86400).toEpochMilli());
        return new Invitation(token);
    }

    private Invite invite(String token, String kind) {
        var rows = jdbc.query("SELECT * FROM ws_invitation WHERE token=? AND kind=?", (rs, number) -> {
            String list = rs.getString("list_id");
            return new Invite(UUID.fromString(rs.getString("sender_id")),
                    list == null ? null : UUID.fromString(list), rs.getLong("expires_at"), rs.getBoolean("used"),
                    rs.getBoolean("add_as_friend"));
        }, token, kind);
        if (rows.isEmpty()) {
            throw new DomainException(NOT_FOUND);
        }
        Invite invite = rows.getFirst();
        if (invite.used()) {
            throw new DomainException(ALREADY_USED);
        }
        if (clock.millis() >= invite.expiresAt()) {
            throw new DomainException(EXPIRED);
        }
        return invite;
    }

    private void consume(String token) {
        jdbc.update("UPDATE ws_invitation SET used=TRUE WHERE token=?", token);
    }

    private void capacity(UUID listId) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM ws_owner WHERE list_id=?", Integer.class, id(listId)) >= 2) {
            throw new DomainException(OWNER_LIMIT);
        }
    }

    private void rejectOwnReservations(UUID actor, UUID listId) {
        if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM ws_wish w JOIN ws_guest g ON g.token_hash=w.guest_hash
                WHERE w.list_id=? AND g.account_id=?
                """, Integer.class, id(listId), id(actor)) > 0) {
            throw new DomainException(RESERVED_ITEM);
        }
    }

    private int reservationCount(String guestHash, UUID listId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish WHERE list_id=? AND guest_hash=?",
                Integer.class, id(listId), guestHash);
    }

    private ListRow listRow(ResultSet rs, int row) throws SQLException {
        return new ListRow(UUID.fromString(rs.getString("id")), rs.getString("title"),
                rs.getObject("occasion", LocalDate.class), rs.getObject("expires_on", LocalDate.class),
                ZoneId.of(rs.getString("zone_id")), rs.getString("share_token"));
    }

    private Item itemRow(ResultSet rs, int row) throws SQLException {
        String url = rs.getString("url");
        String marketplace = rs.getString("marketplace");
        return new Item(UUID.fromString(rs.getString("id")), rs.getString("description"),
                url == null ? null : URI.create(url), marketplace == null ? null : Marketplace.valueOf(marketplace),
                rs.getBigDecimal("price"), rs.getString("guest_hash"));
    }

    private <T> T tx(Supplier<T> action) {
        return database.wishlists(action);
    }

    private record ListRow(
            UUID id, String title, LocalDate occasion, LocalDate expiresOn, ZoneId zone, String shareToken
    ) {}

    private record Item(
            UUID id, String description, URI url, Marketplace marketplace, BigDecimal price, String guestHash
    ) {}

    private record Guest(UUID account) {}

    private record Invite(UUID sender, UUID listId, long expiresAt, boolean used, boolean addAsFriend) {}
}
