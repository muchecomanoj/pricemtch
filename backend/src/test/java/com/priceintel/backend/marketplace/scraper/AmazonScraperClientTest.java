package com.priceintel.backend.marketplace.scraper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.exception.MarketplaceApiException;
import com.priceintel.backend.marketplace.model.SearchResult;
import com.priceintel.backend.marketplace.model.SearchResultItem;

/**
 * The client against the amazon-scrapping-tool API: GET /api/product/{asin}?region=..
 * Payloads are trimmed copies of what that service returns.
 */
class AmazonScraperClientTest {

    private static final String BASE = "http://192.168.10.189:8000";

    /** amazon.co.uk answered in its own currency. */
    private static final String OK_UK_GBP = """
            {"asin":"B08RC6981L","region":"uk","status":"ok","url":"https://www.amazon.co.uk/dp/B08RC6981L",
             "title":"INFURTURE H1 Active Noise Cancelling Headphones","brand":"INFURTURE",
             "price":29.99,"price_text":"£29.99","currency":"GBP","marketplace_currency":"GBP",
             "price_is_local":true,"rating":4.3,"reviews_count":1200,
             "details":{"Brand":"INFURTURE","Model Number":"BN601A","UPC":"788404793994"}}
            """;

    /** amazon.co.uk opened from India: Amazon quoted rupees. */
    private static final String OK_UK_INR = """
            {"asin":"B08RC6981L","region":"uk","status":"ok",
             "title":"INFURTURE H1 Active Noise Cancelling Headphones","brand":"INFURTURE",
             "price":3837.7,"price_text":"INR3837.70","currency":"INR","marketplace_currency":"GBP",
             "price_is_local":false,"details":{"Brand":"INFURTURE"}}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AmazonScraperProperties props = new AmazonScraperProperties();
    private MockRestServiceServer server;
    private AmazonScraperClient client;

    @BeforeEach
    void setUp() {
        props.setEnabled(true);
        props.setBaseUrl(BASE + "/");
        props.setApi("fastapi");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new AmazonScraperClient(props, builder.build(), null);
    }

    @Test
    @DisplayName("calls GET /api/product/{asin}?region=uk for amazon.co.uk")
    void requestShape() throws Exception {
        server.expect(requestTo(BASE + "/api/product/B08RC6981L?region=uk"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(OK_UK_GBP, MediaType.APPLICATION_JSON));

        JsonNode out = mapper.readTree(client.getProduct("b08rc6981l", "co.uk", false));

        server.verify();
        assertThat(out.path("found").asBoolean()).isTrue();
        assertThat(out.path("marketplace").asText()).isEqualTo("co.uk");
        assertThat(out.path("product_name").asText()).startsWith("INFURTURE H1");
        assertThat(out.path("price").path("amount").decimalValue()).isEqualByComparingTo("29.99");
        assertThat(out.path("price").path("currency").asText()).isEqualTo("GBP");
        assertThat(out.path("price_status").asText()).isEqualTo("ok");
        assertThat(out.path("details").path("brand").asText()).isEqualTo("INFURTURE");
        assertThat(out.path("details").path("UPC").asText()).isEqualTo("788404793994");
    }

    @Test
    @DisplayName("other storefronts use the service's region codes")
    void regionCodes() {
        assertThat(FastApiScraperTranslator.regionForDomain("co.uk")).isEqualTo("uk");
        assertThat(FastApiScraperTranslator.regionForDomain("de")).isEqualTo("de");
        assertThat(FastApiScraperTranslator.regionForDomain("co.jp")).isEqualTo("jp");
        assertThat(FastApiScraperTranslator.regionForDomain("com.au")).isEqualTo("au");
        assertThat(FastApiScraperTranslator.regionForDomain("com")).isEqualTo("us");
        assertThat(FastApiScraperTranslator.regionForDomain("co.za")).isNull();
    }

    @Test
    @DisplayName("a local price reaches the search result")
    void localPriceIsUsed() {
        server.expect(requestTo(BASE + "/api/product/B08RC6981L?region=uk"))
                .andRespond(withSuccess(OK_UK_GBP, MediaType.APPLICATION_JSON));
        SearchResult r = new AmazonScraperNormalizer(mapper).toSearchResult(
                client.getProduct("B08RC6981L", "co.uk", false), "B08RC6981L", "GB", false);

        SearchResultItem item = r.getItems().get(0);
        assertThat(item.getPrice()).isEqualByComparingTo(new BigDecimal("29.99"));
        assertThat(item.getCurrency()).isEqualTo("GBP");
        assertThat(item.getStorefront()).isEqualTo("GB");
        assertThat(item.getTitle()).startsWith("INFURTURE H1");
    }

    @Test
    @DisplayName("rupees on a UK page are not recorded as pounds")
    void foreignCurrencyPriceIsDropped() throws Exception {
        server.expect(requestTo(BASE + "/api/product/B08RC6981L?region=uk"))
                .andRespond(withSuccess(OK_UK_INR, MediaType.APPLICATION_JSON));
        String json = client.getProduct("B08RC6981L", "co.uk", false);

        assertThat(mapper.readTree(json).path("price_status").asText()).isEqualTo("localised_currency");
        SearchResult r = new AmazonScraperNormalizer(mapper).toSearchResult(json, "B08RC6981L", "GB", true);
        assertThat(r.getItems().get(0).getPrice()).isNull();
        assertThat(r.getNote()).contains("foreign currency");
    }

    @Test
    @DisplayName("rupees converted by the scraper become an estimated pound price")
    void convertedPriceIsAnEstimate() throws Exception {
        String body = OK_UK_INR.replace("\"price_is_local\":false,",
                "\"price_is_local\":false,\"converted_price\":31.47,\"converted_currency\":\"GBP\","
                        + "\"fx_rate\":0.008313,\"fx_source\":\"open.er-api.com\",");
        server.expect(requestTo(BASE + "/api/product/B08RC6981L?region=uk"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        String json = client.getProduct("B08RC6981L", "co.uk", false);

        JsonNode out = mapper.readTree(json);
        assertThat(out.path("price_status").asText()).isEqualTo("converted");
        assertThat(out.path("price").path("original").path("currency").asText()).isEqualTo("INR");

        SearchResultItem accepted = new AmazonScraperNormalizer(mapper)
                .toSearchResult(json, "B08RC6981L", "GB", true).getItems().get(0);
        assertThat(accepted.getPrice()).isEqualByComparingTo("31.47");
        assertThat(accepted.getCurrency()).isEqualTo("GBP");
        assertThat(accepted.isPriceEstimated()).isTrue();

        SearchResultItem refused = new AmazonScraperNormalizer(mapper)
                .toSearchResult(json, "B08RC6981L", "GB", false).getItems().get(0);
        assertThat(refused.getPrice()).isNull();
    }

    @Test
    @DisplayName("404 is 'not on this storefront', returned as null")
    void notFound() {
        server.expect(requestTo(BASE + "/api/product/B000000000?region=de"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"asin\":\"B000000000\",\"status\":\"not_found\",\"error\":\"not found\"}"));
        assertThat(client.getProduct("B000000000", "de", false)).isNull();
    }

    @Test
    @DisplayName("a scraper failure is an exception carrying its message")
    void failure() {
        server.expect(requestTo(BASE + "/api/product/B08RC6981L?region=uk"))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"status\":\"error\",\"error\":\"Failed after 5 attempts: blocked\"}"));
        assertThatThrownBy(() -> client.getProduct("B08RC6981L", "co.uk", false))
                .isInstanceOf(MarketplaceApiException.class)
                .hasMessageContaining("502")
                .hasMessageContaining("blocked");
    }

    @Test
    @DisplayName("an unsupported storefront is refused before any call")
    void unsupportedStorefront() {
        assertThatThrownBy(() -> client.getProduct("B08RC6981L", "co.za", false))
                .isInstanceOf(MarketplaceApiException.class);
        server.verify();
    }
}
