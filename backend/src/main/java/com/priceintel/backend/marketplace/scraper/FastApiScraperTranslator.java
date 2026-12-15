package com.priceintel.backend.marketplace.scraper;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.priceintel.backend.exception.MarketplaceApiException;

/**
 * Reads the FastAPI scraper ({@code GET /api/product/{asin}?region=uk}) and
 * rewrites its answer in the Flask scraper's shape, so everything downstream
 * reads one format whichever service is configured.
 *
 * <p><b>The currency is checked against {@code price_text}, not trusted from
 * {@code currency}.</b> Older versions of the service reported the storefront's
 * currency regardless of what the page quoted: seen live, {@code "price":
 * 3785.11, "currency": "GBP", "price_text": "INR3785.11"} — rupees labelled as
 * pounds, a hundred times too high. Current versions say so themselves with
 * {@code price_is_local}. Either way a foreign quote is never passed on as a
 * shelf price: when the service converted it ({@code converted_price}) it goes
 * through as {@code converted}, which the normaliser shows as an estimate only
 * if {@code amazon.scraper.accept-converted-prices} is on; otherwise the price
 * is withheld.</p>
 */
public final class FastApiScraperTranslator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Each region's own currency, which a domestic price is quoted in. */
    private static final Map<String, String> CURRENCY_BY_REGION = Map.ofEntries(
            Map.entry("us", "USD"), Map.entry("ca", "CAD"), Map.entry("mx", "MXN"),
            Map.entry("br", "BRL"), Map.entry("uk", "GBP"), Map.entry("de", "EUR"),
            Map.entry("fr", "EUR"), Map.entry("it", "EUR"), Map.entry("es", "EUR"),
            Map.entry("nl", "EUR"), Map.entry("be", "EUR"), Map.entry("se", "SEK"),
            Map.entry("pl", "PLN"), Map.entry("tr", "TRY"), Map.entry("ae", "AED"),
            Map.entry("sa", "SAR"), Map.entry("eg", "EGP"), Map.entry("in", "INR"),
            Map.entry("jp", "JPY"), Map.entry("au", "AUD"), Map.entry("sg", "SGD"));

    /** "$" is left out: it is both USD and CAD, so it proves nothing either way. */
    private static final Map<String, String> CURRENCY_BY_SYMBOL = Map.of(
            "£", "GBP", "€", "EUR", "₹", "INR");

    private static final Pattern LEADING_CODE = Pattern.compile("^\\s*([A-Z]{3})");

    private FastApiScraperTranslator() {
    }

    /** The service's region code for one of our domains ({@code co.uk} becomes {@code uk}). */
    public static String regionForDomain(String domain) {
        String country = AmazonScraperClient.countryForDomain(domain);
        if (country == null) {
            return null;
        }
        // The service uses the ISO code in lower case, except the UK.
        return "GB".equals(country) ? "uk" : country.toLowerCase(Locale.ROOT);
    }

    /**
     * @param domain the Flask-style domain that was asked for, e.g. {@code co.uk}
     * @return the body in the Flask shape, or null when the ASIN is not on that storefront
     * @throws MarketplaceApiException when the service could not read the page
     *         (blocked, captcha, timeout) — a failure to retry, not an absent product
     */
    public static String toFlaskShape(String body, String domain) {
        JsonNode in;
        try {
            in = MAPPER.readTree(body);
        } catch (Exception e) {
            throw new MarketplaceApiException("Could not parse the Amazon scraper response: "
                    + e.getMessage(), e);
        }
        String status = in.path("status").asText("").toLowerCase(Locale.ROOT);
        if ("not_found".equals(status)) {
            return null;
        }
        if (!"ok".equals(status)) {
            throw new MarketplaceApiException("Amazon scraper could not read "
                    + in.path("asin").asText("the page") + " (status '" + status + "'"
                    + (in.hasNonNull("error") ? ": " + in.path("error").asText() : "") + ")");
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("found", true);
        out.put("asin", in.path("asin").asText(null));
        out.put("marketplace", domain);
        out.put("product_name", in.path("title").asText(null));

        ObjectNode details = out.putObject("details");
        JsonNode srcDetails = in.path("details");
        for (Iterator<String> it = srcDetails.fieldNames(); it.hasNext();) {
            String key = it.next();
            JsonNode v = srcDetails.path(key);
            if (v.isValueNode()) {
                details.put(key, v.asText());
            }
        }
        if (in.hasNonNull("brand")) {
            details.put("brand", in.path("brand").asText());
        }

        String expected = CURRENCY_BY_REGION.get(regionForDomain(domain));
        BigDecimal amount = in.hasNonNull("price") ? in.path("price").decimalValue() : null;
        String priceText = in.path("price_text").asText(null);
        String quoted = currencyOf(priceText);
        if (amount == null) {
            out.put("price_status", "unavailable");
        } else if ((quoted != null && expected != null && !quoted.equals(expected))
                || !in.path("price_is_local").asBoolean(true)) {
            // Quoted in the reader's currency, not the storefront's.
            String convertedTo = in.path("converted_currency").asText(null);
            if (in.path("converted_price").isNumber() && convertedTo != null
                    && convertedTo.equals(expected)) {
                out.put("price_status", "converted");
                ObjectNode price = out.putObject("price");
                price.put("amount", in.path("converted_price").decimalValue());
                price.put("currency", convertedTo);
                price.put("converted", true);
                ObjectNode original = price.putObject("original");
                original.put("currency", quoted != null ? quoted : in.path("currency").asText(null));
                original.put("raw", priceText);
                ObjectNode fx = price.putObject("fx");
                fx.put("rate", in.path("fx_rate").asText(""));
                fx.put("source", in.path("fx_source").asText(null));
            } else {
                out.put("price_status", "localised_currency");
            }
        } else {
            out.put("price_status", "ok");
            ObjectNode price = out.putObject("price");
            price.put("amount", amount);
            price.put("currency", expected != null ? expected : in.path("currency").asText(null));
            price.put("converted", false);
            price.put("raw", priceText);
        }
        return out.toString();
    }

    /** The currency a page's price text was written in, or null when it does not say. */
    static String currencyOf(String priceText) {
        if (priceText == null || priceText.isBlank()) {
            return null;
        }
        Matcher m = LEADING_CODE.matcher(priceText);
        if (m.find()) {
            return m.group(1);
        }
        for (Map.Entry<String, String> e : CURRENCY_BY_SYMBOL.entrySet()) {
            if (priceText.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }
}
