package ru.wishlist.contract;

import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.ContractSupport.expect;
import static ru.wishlist.contract.DomainException.Code.*;
import static ru.wishlist.contract.WishlistService.*;

@DisplayName("Текстовые пожелания и вкладки маркетплейсов для веба и мобильной страницы")
class WishlistContentsContractTest {
    private final UUID owner = UUID.randomUUID();
    private final ContractSupport.MutableClock clock =
            new ContractSupport.MutableClock("2030-01-10T12:00:00Z");
    private WishlistService service;

    @BeforeEach
    void setUp() {
        service = ContractSupport.factory().wishlists(clock);
    }

    @Test
    @DisplayName("Обычному пожеланию не нужна ссылка, цена или маркетплейс")
    void textWishRequiresOnlyText() {
        UUID listId = createList();
        TextWish wish = service.addText(owner, listId, "Хочу провести выходные у моря 🌊");
        Contents contents = service.ownerContents(owner, listId);

        assertNotNull(wish.id());
        assertEquals("Хочу провести выходные у моря 🌊", wish.text());
        assertEquals(List.of(wish), contents.textWishes());
        assertTrue(contents.marketplaceGroups().isEmpty());
    }

    @Test
    @DisplayName("Текст сохраняет переносы строк и Unicode, крайние пробелы убираются")
    void textKeepsUserFormatting() {
        UUID listId = createList();
        TextWish wish = service.addText(owner, listId, "  Шарф 🧣\nЦвет: зелёный\nБез шерсти  ");

        assertEquals("Шарф 🧣\nЦвет: зелёный\nБез шерсти", wish.text());
    }

    @Test
    @DisplayName("Текст и товары попадают в разные разделы, товары — в соответствующие вкладки")
    void mixedContentsAreSeparatedByTypeAndMarketplace() {
        UUID listId = createList();
        TextWish text = service.addText(owner, listId, "Ужин вместе");
        ProductWish ozon = product(listId, "Книга", "https://www.ozon.ru/product/book-123/");
        ProductWish wb = product(listId, "Плед", "https://www.wildberries.ru/catalog/123/detail.aspx");
        String token = service.share(owner, listId);

        Contents contents = service.sharedContents(token);

        assertEquals(List.of(text), contents.textWishes());
        assertEquals(Set.of(Marketplace.OZON, Marketplace.WILDBERRIES), contents.marketplaceGroups().keySet());
        assertEquals(List.of(ozon), contents.marketplaceGroups().get(Marketplace.OZON));
        assertEquals(List.of(wb), contents.marketplaceGroups().get(Marketplace.WILDBERRIES));
        assertEquals(List.of(ozon), service.productsFor(token, Marketplace.OZON));
        assertEquals(List.of(wb), service.productsFor(token, Marketplace.WILDBERRIES));
    }

    @Test
    @DisplayName("Пустые вкладки маркетплейсов не отображаются, фильтр возвращает пустую коллекцию")
    void emptyMarketplaceGroupsAreOmitted() {
        UUID listId = createList();
        product(listId, "Плед", "https://www.wildberries.ru/catalog/123/detail.aspx");
        String token = service.share(owner, listId);

        assertFalse(service.sharedContents(token).marketplaceGroups().containsKey(Marketplace.OZON));
        assertTrue(service.productsFor(token, Marketplace.OZON).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "https://ozon.ru/product/book-123/, OZON",
            "https://www.ozon.ru/product/book-123/, OZON",
            "https://www.wildberries.ru/catalog/123/detail.aspx, WILDBERRIES",
            "https://market.yandex.ru/product/123, YANDEX_MARKET",
            "https://aliexpress.ru/item/123.html, ALIEXPRESS",
            "https://www.aliexpress.com/item/123.html, ALIEXPRESS",
            "https://handmade.example/gifts/123, OTHER"
    })
    @DisplayName("Маркетплейс определяется сервером по разрешённому домену ссылки")
    void marketplaceIsDerivedFromUrl(String url, Marketplace expected) {
        UUID listId = createList();

        assertEquals(expected, product(listId, "Желание", url).marketplace());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://ozon.ru.evil.example/item",
            "https://not-ozon.ru/item",
            "https://evil.example/ozon.ru/product",
            "https://evil.example/?redirect=https://ozon.ru/product",
            "https://wildberries.ru.evil.example/item"
    })
    @DisplayName("Упоминание маркетплейса в чужом домене, пути или query не создаёт ложную вкладку")
    void lookalikeUrlsAreNotClassifiedAsTrustedMarketplace(String url) {
        UUID listId = createList();

        assertEquals(Marketplace.OTHER, product(listId, "Ссылка", url).marketplace());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "javascript:alert(1)",
            "data:text/html,test",
            "file:///etc/passwd",
            "ftp://example.org/item",
            "http://ozon.ru/product/123",
            "/relative/path",
            "https:///missing-host",
            "https://ozon.ru@evil.example/item"
    })
    @DisplayName("Опасные схемы, относительные URL и ссылки с userinfo отклоняются")
    void unsafeUrlsAreRejected(String url) {
        UUID listId = createList();

        expect(VALIDATION, () -> product(listId, "Ссылка", url));
        assertTrue(service.ownerContents(owner, listId).marketplaceGroups().isEmpty());
    }

    @Test
    @DisplayName("Ссылка сохраняет значимые параметры товара и якорь")
    void productUrlKeepsSelectionParameters() {
        UUID listId = createList();
        URI url = URI.create("https://www.ozon.ru/product/book-123/?color=green&size=M#details");

        ProductWish wish = service.addProduct(owner, listId, "Зелёный шарф", url);

        assertEquals(url, wish.url());
        assertEquals("Зелёный шарф", wish.title());
    }

    @Test
    @DisplayName("Каждое пожелание имеет уникальный ID даже при одинаковом содержимом")
    void duplicateTextDoesNotOverwriteExistingWish() {
        UUID listId = createList();
        TextWish first = service.addText(owner, listId, "Книга");
        TextWish second = service.addText(owner, listId, "Книга");

        assertNotEquals(first.id(), second.id());
        assertEquals(2, service.ownerContents(owner, listId).textWishes().size());
    }

    @Test
    @DisplayName("Пожелания разных списков не смешиваются при просмотре и фильтрации")
    void contentsAreIsolatedBetweenLists() {
        UUID first = createList();
        UUID second = createList();
        ProductWish a = product(first, "Первая книга", "https://ozon.ru/product/first/");
        ProductWish b = product(second, "Вторая книга", "https://ozon.ru/product/second/");
        String firstToken = service.share(owner, first);
        String secondToken = service.share(owner, second);

        assertEquals(List.of(a), service.productsFor(firstToken, Marketplace.OZON));
        assertEquals(List.of(b), service.productsFor(secondToken, Marketplace.OZON));
    }

    @Test
    @DisplayName("Порядок вкладок стабилен и не зависит от порядка добавления товаров")
    void marketplaceTabsHaveStableOrder() {
        UUID listId = createList();
        product(listId, "Другой магазин", "https://handmade.example/item");
        product(listId, "Яндекс", "https://market.yandex.ru/product/1");
        product(listId, "Ozon", "https://ozon.ru/product/1/");
        String token = service.share(owner, listId);

        assertEquals(
                List.of(Marketplace.OZON, Marketplace.YANDEX_MARKET, Marketplace.OTHER),
                new ArrayList<>(service.sharedContents(token).marketplaceGroups().keySet())
        );
    }

    @Test
    @DisplayName("Удаление пожелания убирает его из всех представлений и удаляет пустую вкладку")
    void deletingLastProductRemovesMarketplaceTab() {
        UUID listId = createList();
        ProductWish wish = product(listId, "Книга", "https://ozon.ru/product/1/");
        String token = service.share(owner, listId);

        service.removeItem(owner, listId, wish.id());

        assertTrue(service.sharedContents(token).marketplaceGroups().isEmpty());
        assertTrue(service.productsFor(token, Marketplace.OZON).isEmpty());
    }

    @Test
    @DisplayName("Публичное содержимое недоступно после истечения срока списка")
    void expiredListDoesNotExposeContentsOrFilteredProducts() {
        ListView list = service.create(owner, new CreateList(
                "До сегодня", null, LocalDate.parse("2030-01-10"), ZoneId.of("Europe/Moscow")
        ));
        product(list.id(), "Книга", "https://ozon.ru/product/1/");
        String token = service.share(owner, list.id());
        clock.set("2030-01-10T21:00:00Z");

        expect(EXPIRED, () -> service.sharedContents(token));
        expect(EXPIRED, () -> service.productsFor(token, Marketplace.OZON));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n\t"})
    @DisplayName("Пустое текстовое пожелание отклоняется")
    void blankTextIsRejected(String text) {
        UUID listId = createList();

        expect(VALIDATION, () -> service.addText(owner, listId, text));
    }

    @Test
    @DisplayName("SQL-подобный текст остаётся текстом и не меняет остальные пожелания")
    void sqlLikeTextCannotChangeOtherData() {
        UUID listId = createList();
        TextWish regular = service.addText(owner, listId, "Обычное желание");
        TextWish suspicious = service.addText(owner, listId, "'); DROP TABLE wishes; --");

        assertEquals("'); DROP TABLE wishes; --", suspicious.text());
        assertEquals(List.of(regular, suspicious), service.ownerContents(owner, listId).textWishes());
    }

    @Test
    @DisplayName("Неизвестная ссылка списка не раскрывает содержимое")
    void unknownShareTokenIsRejected() {
        expect(NOT_FOUND, () -> service.sharedContents("unknown-token"));
        expect(NOT_FOUND, () -> service.productsFor("unknown-token", Marketplace.OZON));
    }

    private UUID createList() {
        return service.create(owner, new CreateList("Желания", null, null, ZoneId.of("Europe/Moscow"))).id();
    }

    private ProductWish product(UUID listId, String title, String url) {
        return service.addProduct(owner, listId, title, URI.create(url));
    }
}
