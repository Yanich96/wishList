package ru.wishlist.application;

import java.time.Clock;

import ru.wishlist.contract.ServiceFactory;
import ru.wishlist.contract.TelegramAuthService;
import ru.wishlist.contract.WishlistService;

public final class ApplicationServiceFactory implements ServiceFactory {
    @Override
    public TelegramAuthService auth(
            Clock clock,
            TelegramAuthService.MessageSender sender,
            TelegramAuthService.CodeGenerator codes,
            AuthPolicy policy
    ) {
        return new TelegramAuthentication(clock, sender, codes, policy);
    }

    @Override
    public WishlistService wishlists(Clock clock) {
        return new Wishlists(clock);
    }
}
