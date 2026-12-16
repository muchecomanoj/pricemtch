package com.priceintel.backend.ai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.databind.JsonNode;
import com.priceintel.backend.exception.AiException;

import lombok.extern.slf4j.Slf4j;

/**
 * Asks an OpenAI model a question it answers by searching the web, through the
 * Responses API ({@code POST /responses} with the {@code web_search} tool).
 *
 * <p>Separate from {@link OpenAiGateway} because it is a different API with a
 * different shape and a much longer wait: one answer is several web searches
 * and takes 15-60 seconds.</p>
 */
@Slf4j
@Component
public class OpenAiWebSearchClient {

    /** What to ask, and the JSON shape the answer must have. */
    public record Question(String instructions, String input, String country,
            List<String> onlyDomains, String schemaName, Map<String, Object> schema) {
    }

    /**
     * @param text     the model's JSON answer
     * @param sources  every page address the search returned or opened
     * @param searches web searches made, which OpenAI charges for one by one
     */
    public record Answer(String text, Set<String> sources, int searches,
            int inputTokens, int outputTokens) {
    }

    private static final long BACKOFF_MS = 5_000;

    private final OpenAiProperties props;
    private final RestClient restClient;

    public OpenAiWebSearchClient(OpenAiProperties props) {
        this.props = props;
        this.restClient = RestClient.builder()
                .baseUrl(props.getBaseUrl())
                .requestFactory(ClientHttpRequestFactories.get(ClientHttpRequestFactorySettings.DEFAULTS
                        .withConnectTimeout(Duration.ofMillis(props.getConnectTimeoutMs()))
                        .withReadTimeout(Duration.ofMillis(props.getProductSearchTimeoutMs()))))
                .build();
    }

    public Answer ask(Question q) {
        if (!props.isProductSearchAvailable()) {
            throw new AiException("AI search is not set up", AiException.Reason.NOT_CONFIGURED, null);
        }
        return read(post(body(q)));
    }

    private Map<String, Object> body(Question q) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("type", "web_search");
        if (q.country() != null) {
            tool.put("user_location", Map.of("type", "approximate", "country", q.country()));
        }
        // OpenAI takes one list or the other, not both.
        if (!q.onlyDomains().isEmpty()) {
            tool.put("filters", Map.of("allowed_domains", q.onlyDomains()));
        } else if (!props.getProductSearchBlockedDomains().isEmpty()) {
            tool.put("filters", Map.of("blocked_domains", props.getProductSearchBlockedDomains()));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", props.getProductSearchModel());
        body.put("instructions", q.instructions());
        body.put("input", q.input());
        body.put("tools", List.of(tool));
        // Without this the model may answer from memory, and a remembered price
        // is indistinguishable from a read one.
        body.put("tool_choice", "required");
        body.put("max_tool_calls", props.getProductSearchMaxSearches());
        body.put("reasoning", Map.of("effort", "low"));
        body.put("text", Map.of("format", Map.of("type", "json_schema", "name", q.schemaName(),
                "strict", true, "schema", q.schema())));
        body.put("include", List.of("web_search_call.action.sources"));
        body.put("store", false);
        return body;
    }

    private JsonNode post(Map<String, Object> body) {
        for (int attempt = 1; ; attempt++) {
            try {
                JsonNode response = restClient.post().uri("/responses")
                        .header("Authorization", "Bearer " + props.getApiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(JsonNode.class);
                if (response == null) {
                    throw new AiException("The AI search returned an empty response");
                }
                return response;
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();
                String error = e.getResponseBodyAsString().replaceAll("\\s+", " ").trim();
                log.warn("AI web search HTTP {} (attempt {}): {}", status, attempt,
                        error.length() <= 400 ? error : error.substring(0, 400));
                // An empty balance also answers 429, and waiting does not refill it.
                boolean noCredit = error.contains("insufficient_quota");
                boolean passing = status >= 500 || (status == 429 && !noCredit);
                if (passing && attempt <= props.getMaxRetries()) {
                    pause(attempt);
                    continue;
                }
                throw noCredit
                        ? new AiException("The OpenAI account has run out of credit",
                                AiException.Reason.AUTHENTICATION, e)
                        : new AiException("The AI search failed with HTTP " + status,
                                AiException.reasonForStatus(status), e);
            } catch (ResourceAccessException e) {
                // Not retried: the searches already made are charged, and the
                // next attempt would pay for them again.
                throw new AiException("The AI search did not answer in time", e);
            }
        }
    }

    static Answer read(JsonNode response) {
        if (!"completed".equals(response.path("status").asText("completed"))) {
            throw new AiException("The AI search stopped before finishing ("
                    + response.path("incomplete_details").path("reason").asText("no reason given") + ")");
        }
        StringBuilder text = new StringBuilder();
        Set<String> sources = new LinkedHashSet<>();
        int searches = 0;
        for (JsonNode item : response.path("output")) {
            if ("web_search_call".equals(item.path("type").asText())) {
                JsonNode action = item.path("action");
                if ("search".equals(action.path("type").asText())) {
                    searches++;
                }
                List<String> urls = new ArrayList<>();
                urls.add(action.path("url").asText(""));
                action.path("sources").forEach(s -> urls.add(s.path("url").asText("")));
                urls.stream().filter(u -> !u.isBlank()).forEach(sources::add);
            } else if ("message".equals(item.path("type").asText())) {
                item.path("content").forEach(c -> text.append(c.path("text").asText("")));
            }
        }
        JsonNode usage = response.path("usage");
        return new Answer(text.toString(), sources, searches,
                usage.path("input_tokens").asInt(), usage.path("output_tokens").asInt());
    }

    private void pause(int attempt) {
        try {
            Thread.sleep(BACKOFF_MS * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException("The AI search was interrupted", e);
        }
    }
}
