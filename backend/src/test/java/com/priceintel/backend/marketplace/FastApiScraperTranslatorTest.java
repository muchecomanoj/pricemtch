package com.priceintel.backend.marketplace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.exception.MarketplaceApiException;
import com.priceintel.backend.marketplace.model.SearchResult;
import com.priceintel.backend.marketplace.scraper.AmazonScraperNormalizer;
import com.priceintel.backend.marketplace.scraper.FastApiScraperTranslator;

/** The FastAPI scraper's answers, as it gave them on 9 December, read through the normal path. */
class FastApiScraperTranslatorTest {

    private final AmazonScraperNormalizer normalizer = new AmazonScraperNormalizer(new ObjectMapper());

    private SearchResult read(String body) {
        return normalizer.toSearchResult(FastApiScraperTranslator.toFlaskShape(body, "co.uk"),
                "B08RC6981L", "GB", true);
    }

    @Test
    @DisplayName("a price quoted in pounds on amazon.co.uk is used")
    void domesticPrice() {
        var item = read("""
                {"asin":"B08RC6981L","region":"uk","title":"INFURTURE H1 Headphones",
                 "brand":"INFURTURE","price":31.99,"price_text":"£31.99","currency":"GBP",
                 "details":{"Model Number":"BN601A"},"status":"ok"}
                """).getItems().get(0);

        assertThat(item.getPrice()).isEqualByComparingTo("31.99");
        assertThat(item.getCurrency()).isEqualTo("GBP");
        assertThat(item.getStorefront()).isEqualTo("GB");
        assertThat(item.getTitle()).contains("INFURTURE");
        assertThat(item.getUrl()).contains("amazon.co.uk");
    }

    @Test
    @DisplayName("rupees labelled as pounds are not taken as pounds")
    void foreignCurrencyIsWithheld() {
        // Real answer: 3785.11 is rupees (about £31); the service called it GBP.
        SearchResult result = read("""
                {"asin":"B08RC6981L","region":"uk","title":"INFURTURE H1 Headphones",
                 "price":3785.11,"price_text":"INR3785.11","currency":"GBP","status":"ok"}
                """);

        assertThat(result.getItems().get(0).getPrice()).isNull();
        assertThat(result.getNote()).contains("foreign currency");
    }

    @Test
    @DisplayName("a page with no price is a listing without a price")
    void noPrice() {
        var item = read("""
                {"asin":"B0021LQ3PM","region":"uk","title":"Sparco WWW T-Shirt","price":null,
                 "price_text":null,"currency":"GBP","status":"ok"}
                """).getItems().get(0);

        assertThat(item.getTitle()).isEqualTo("Sparco WWW T-Shirt");
        assertThat(item.getPrice()).isNull();
    }

    @Test
    @DisplayName("not found is no results, not an error")
    void notFound() {
        assertThat(FastApiScraperTranslator.toFlaskShape("""
                {"asin":"B000000000","region":"uk","status":"not_found"}
                """, "co.uk")).isNull();
    }

    @Test
    @DisplayName("a blocked page is a failure to retry, not an absent product")
    void blocked() {
        assertThatThrownBy(() -> FastApiScraperTranslator.toFlaskShape("""
                {"asin":"B08RC6981L","region":"uk","status":"blocked","error":"captcha"}
                """, "co.uk"))
                .isInstanceOf(MarketplaceApiException.class).hasMessageContaining("blocked");
    }

    @Test
    @DisplayName("our domains map to the service's region codes")
    void regions() {
        assertThat(FastApiScraperTranslator.regionForDomain("co.uk")).isEqualTo("uk");
        assertThat(FastApiScraperTranslator.regionForDomain("de")).isEqualTo("de");
        assertThat(FastApiScraperTranslator.regionForDomain("in")).isEqualTo("in");
    }
}
