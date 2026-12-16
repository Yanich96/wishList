package ru.wishlist.web;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.WishlistService.*;
import ru.wishlist.persistence.JdbcTelegramAuthentication;
import ru.wishlist.persistence.JdbcWishlists;
import ru.wishlist.persistence.TelegramWishlistBot;

import static ru.wishlist.web.AuthenticationApi.actor;
import static ru.wishlist.web.AuthenticationApi.actorOrNull;

@RestController
@RequestMapping("/api")
public class WishlistApi {
    private final JdbcWishlists lists;
    private final JdbcTelegramAuthentication auth;
    private final GuestCookies guests;
    private final TelegramWishlistBot bot;

    public WishlistApi(JdbcWishlists lists, JdbcTelegramAuthentication auth, GuestCookies guests, TelegramWishlistBot bot) {
        this.lists = lists;
        this.auth = auth;
        this.guests = guests;
        this.bot = bot;
    }

    @PostMapping("/lists")
    public ListView create(@RequestBody CreateList body, Authentication authentication) {
        return lists.create(actor(authentication), body);
    }

    @GetMapping("/lists")
    public Page<ListView> owned(
            Authentication authentication,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return lists.owned(actor(authentication), page, size);
    }

    @GetMapping("/lists/{id}")
    public ListView owned(@PathVariable UUID id, Authentication authentication) {
        return lists.readAsOwner(actor(authentication), id);
    }

    @PatchMapping("/lists/{id}/expiration")
    public void expiration(
            @PathVariable UUID id, @RequestBody Expiration body, Authentication authentication
    ) {
        lists.changeExpiration(actor(authentication), id, body.expiresOn());
    }

    @PostMapping("/lists/{id}/share")
    public Map<String, String> share(@PathVariable UUID id, Authentication authentication) {
        String token = lists.share(actor(authentication), id);
        return Map.of("token", token, "path", "/api/public/lists/" + token);
    }

    @PostMapping("/profile/share")
    public Map<String, String> profileShare(Authentication authentication) {
        String token = lists.shareProfile(actor(authentication));
        return Map.of("token", token, "path", "/api/public/profiles/" + token);
    }

    @PostMapping("/lists/{id}/telegram-share")
    public Map<String, String> telegramShare(@PathVariable UUID id, Authentication authentication) {
        return Map.of("url", bot.shareLink(actor(authentication), id));
    }

    @PostMapping("/lists/{id}/items")
    public Object addItem(
            @PathVariable UUID id, @RequestBody ItemBody body, Authentication authentication
    ) {
        UUID owner = actor(authentication);
        if ("TEXT".equals(body.kind()) && body.url() == null) {
            return lists.addText(owner, id, body.description(), body.price());
        }
        if ("PRODUCT".equals(body.kind())) {
            return lists.addProduct(owner, id, body.description(), body.url(), body.price());
        }
        throw new DomainException(DomainException.Code.VALIDATION);
    }

    @GetMapping("/lists/{id}/items")
    public Contents ownerContents(@PathVariable UUID id, Authentication authentication) {
        return lists.ownerContents(actor(authentication), id);
    }

    @DeleteMapping("/lists/{id}/items/{item}")
    public void deleteItem(@PathVariable UUID id, @PathVariable UUID item, Authentication authentication) {
        lists.removeItem(actor(authentication), id, item);
    }

    @GetMapping("/lists/{id}/reservations")
    public List<ReservationView> ownerReservations(@PathVariable UUID id, Authentication authentication) {
        return lists.ownerReservations(actor(authentication), id);
    }

    @PostMapping("/lists/{id}/owner-invitations")
    public Invitation ownerInvitation(
            @PathVariable UUID id,
            @RequestBody(required = false) OwnerInvitationOptions options,
            Authentication authentication
    ) {
        return lists.inviteOwner(actor(authentication), id, options != null && options.addAsFriend());
    }

    public record OwnerInvitationOptions(boolean addAsFriend) {}

    @GetMapping("/owner-invitations/{token}")
    public JdbcWishlists.OwnerInvitationDetails ownerInvitationDetails(
            @PathVariable String token, Authentication authentication
    ) {
        return lists.ownerInvitationDetails(actor(authentication), token);
    }

    @PostMapping("/owner-invitations/{token}/accept")
    public void acceptOwner(@PathVariable String token, Authentication authentication) {
        lists.acceptOwner(actor(authentication), token);
    }

    @GetMapping("/friends")
    public List<FriendView> friends(Authentication authentication) {
        return lists.friends(actor(authentication)).stream().map(id -> {
            var account = auth.account(id);
            return new FriendView(id, account.login());
        }).toList();
    }

    @PostMapping("/friends/invitations")
    public Invitation friendInvitation(Authentication authentication) {
        return lists.inviteFriend(actor(authentication));
    }

    @PostMapping("/friends/invitations/{token}/accept")
    public void acceptFriend(@PathVariable String token, Authentication authentication) {
        lists.acceptFriend(actor(authentication), token);
    }

    @PutMapping("/lists/{id}/owners/{friend}")
    public void addFriendAsOwner(
            @PathVariable UUID id, @PathVariable UUID friend, Authentication authentication
    ) {
        lists.addFriendAsOwner(actor(authentication), id, friend);
    }

    @GetMapping("/public/lists/{token}")
    public ListView shared(@PathVariable String token) {
        return lists.readShared(token);
    }

    @GetMapping("/public/profiles/{token}")
    public Page<SharedList> profile(
            @PathVariable String token,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return lists.readProfile(token, page, size);
    }

    @GetMapping("/public/lists/{token}/items")
    public Contents sharedContents(
            @PathVariable String token,
            @RequestParam(required = false) BigDecimal minPrice,
            @RequestParam(required = false) BigDecimal maxPrice,
            @RequestParam(defaultValue = "true") boolean includeUnpriced
    ) {
        return lists.sharedContents(token, new PriceFilter(minPrice, maxPrice, includeUnpriced));
    }

    @GetMapping("/public/lists/{token}/marketplaces/{marketplace}/items")
    public List<ProductWish> products(
            @PathVariable String token, @PathVariable Marketplace marketplace,
            @RequestParam(required = false) BigDecimal minPrice,
            @RequestParam(required = false) BigDecimal maxPrice,
            @RequestParam(defaultValue = "true") boolean includeUnpriced
    ) {
        return lists.productsFor(token, marketplace, new PriceFilter(minPrice, maxPrice, includeUnpriced));
    }

    @PostMapping("/guest/session")
    public Map<String, String> openGuest(
            @RequestBody GuestBody body, Authentication authentication,
            HttpServletRequest request, HttpServletResponse response
    ) {
        String token = guests.token(request);
        if (token != null) {
            try {
                return Map.of("displayName", lists.existingGuest(token).displayName());
            } catch (DomainException exception) {
                // An expired/deleted cookie can be replaced; a valid session is never reset by a name change.
            }
        }
        GuestSession guest = lists.openGuest(body.displayName(), actorOrNull(authentication));
        guests.save(response, guest.token());
        return Map.of("displayName", guest.displayName());
    }

    @PostMapping("/guest/reservations/{share}/{item}")
    public void reserve(@PathVariable String share, @PathVariable UUID item, HttpServletRequest request) {
        lists.reserve(guests.token(request), share, item);
    }

    @DeleteMapping("/guest/reservations/{share}/{item}")
    public void cancel(@PathVariable String share, @PathVariable UUID item, HttpServletRequest request) {
        lists.cancelReservation(guests.token(request), share, item);
    }

    @GetMapping("/guest/reservations/{share}")
    public List<ReservedWish> myReservations(@PathVariable String share, HttpServletRequest request) {
        return lists.myReservations(guests.token(request), share);
    }

    public record Expiration(LocalDate expiresOn) {}
    public record ItemBody(String kind, String description, URI url, BigDecimal price) {}
    public record GuestBody(String displayName) {}
    public record FriendView(UUID id, String login) {}
}
