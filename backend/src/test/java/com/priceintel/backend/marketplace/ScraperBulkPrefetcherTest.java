package com.priceintel.backend.marketplace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.priceintel.backend.marketplace.scraper.AmazonScraperClient;
import com.priceintel.backend.marketplace.scraper.AmazonScraperProperties;
import com.priceintel.backend.marketplace.scraper.ScraperBulkPrefetcher;

/** Reading a batch of ASINs through the FastAPI scraper's bulk API. */
class ScraperBulkPrefetcherTest {

    private static final String BASE = "http://scraper";

    private final AmazonScraperProperties props = new AmazonScraperProperties();
    private MockRestServiceServer server;
    private ScraperBulkPrefetcher prefetcher;
    private AmazonScraperClient client;

    @BeforeEach
    void setUp() {
        props.setEnabled(true);
        props.setBaseUrl(BASE);
        props.setApi("fastapi");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        RestClient rest = builder.build();
        prefetcher = new ScraperBulkPrefetcher(props, rest);
        client = new AmazonScraperClient(props, rest, prefetcher);
    }

    /** One request with wait=true, answered with the finished batch — as the service does. */
    private void expectJob(String results) {
        server.expect(requestTo(BASE + "/api/bulk")).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"region\":\"uk\",\"wait\":true}"))
                .andRespond(withSuccess("{\"job_id\":\"j1\",\"status\":\"completed\",\"results\":"
                        + results + "}", MediaType.APPLICATION_JSON));
    }

    @Test
    @DisplayName("if the service answers before the batch is done, the job is followed to the end")
    void followsAnUnfinishedJob() {
        server.expect(requestTo(BASE + "/api/bulk"))
                .andRespond(withSuccess("{\"job_id\":\"j2\",\"status\":\"running\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/api/jobs/j2"))
                .andRespond(withSuccess("{\"job_id\":\"j2\",\"status\":\"completed\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/api/jobs/j2?include_results=true"))
                .andRespond(withSuccess("""
                        {"job_id":"j2","status":"completed","results":
                          [{"asin":"B08RC6981L","status":"ok","title":"Headphones"}]}
                        """, MediaType.APPLICATION_JSON));

        assertThat(prefetcher.prefetch(List.of("B08RC6981L"), "GB")).isEqualTo(1);
        server.verify();
    }

    @Test
    @DisplayName("answers from the batch are used without another call to the scraper")
    void batchAnswersAreUsed() {
        expectJob("""
                [{"asin":"B08RC6981L","status":"ok","title":"Headphones","price":31.99,
                  "price_text":"£31.99","currency":"GBP"},
                 {"asin":"B000000000","status":"not_found"}]
                """);

        int parked = prefetcher.prefetch(List.of("b08rc6981l", "B000000000"), "GB");

        assertThat(parked).isEqualTo(2);
        // No further request is expected: verify() fails on any extra call.
        assertThat(client.getProduct("B08RC6981L", "co.uk", false)).contains("\"amount\":31.99");
        assertThat(client.getProduct("B000000000", "co.uk", false)).isNull();
        server.verify();
    }

    @Test
    @DisplayName("a blocked page is not kept, so that row is looked up again on its own")
    void blockedIsLookedUpAgain() {
        expectJob("""
                [{"asin":"B08RC6981L","status":"blocked","error":"captcha"}]
                """);
        server.expect(requestTo(BASE + "/api/product/B08RC6981L?region=uk"))
                .andRespond(withSuccess("""
                        {"asin":"B08RC6981L","status":"ok","title":"Headphones",
                         "price":31.99,"price_text":"£31.99"}
                        """, MediaType.APPLICATION_JSON));

        prefetcher.prefetch(List.of("B08RC6981L"), "GB");

        assertThat(client.getProduct("B08RC6981L", "co.uk", false)).contains("Headphones");
        server.verify();
    }

    @Test
    @DisplayName("an answer is used once: a later search reads the page fresh")
    void usedOnce() {
        expectJob("""
                [{"asin":"B08RC6981L","status":"ok","title":"Headphones","price_text":null}]
                """);
        prefetcher.prefetch(List.of("B08RC6981L"), "GB");

        assertThat(prefetcher.take("B08RC6981L", "co.uk")).isNotNull();
        assertThat(prefetcher.take("B08RC6981L", "co.uk")).isNull();
    }

    @Test
    @DisplayName("a failed batch parks nothing and does not throw")
    void failedBatch() {
        server.expect(requestTo(BASE + "/api/bulk")).andRespond(withServerError());

        assertThat(prefetcher.prefetch(List.of("B08RC6981L"), "GB")).isZero();
        assertThat(prefetcher.take("B08RC6981L", "co.uk")).isNull();
    }

    @Test
    @DisplayName("with the Flask scraper configured, nothing is read in bulk")
    void flaskScraperIsLeftAlone() {
        props.setApi("flask");

        assertThat(prefetcher.applies()).isFalse();
        assertThat(prefetcher.prefetch(List.of("B08RC6981L"), "GB")).isZero();
        server.verify();
    }
}
