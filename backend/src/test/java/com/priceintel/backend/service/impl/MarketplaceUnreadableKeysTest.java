package com.priceintel.backend.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.constants.MarketplaceProvider;
import com.priceintel.backend.dto.request.MarketplaceConfigRequest;
import com.priceintel.backend.dto.response.MarketplaceStatusResponse;
import com.priceintel.backend.entity.MarketplaceConfig;
import com.priceintel.backend.marketplace.amazon.AmazonSpApiProperties;
import com.priceintel.backend.marketplace.amazon.LwaTokenService;
import com.priceintel.backend.marketplace.ebay.EbayApiProperties;
import com.priceintel.backend.marketplace.ebay.EbayOAuthTokenService;
import com.priceintel.backend.marketplace.keepa.KeepaProperties;
import com.priceintel.backend.repository.MarketplaceConfigRepository;
import com.priceintel.backend.utils.EncryptionService;

/**
 * A database copied from another machine carries marketplace keys encrypted with
 * that machine's CRYPTO_SECRET, plus the "Connected" result of a test run there.
 * The super admin screen kept showing that old "Connected" while every search
 * reported Amazon as not configured, because nothing here could read the keys.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MarketplaceUnreadableKeysTest {

    private static final String OLD_SECRET = "the-secret-on-the-old-machine-0123456789";
    private static final String THIS_SECRET = "the-secret-on-this-machine-9876543210ab";

    @Mock MarketplaceConfigRepository repo;
    @Mock LwaTokenService lwaTokenService;
    @Mock EbayOAuthTokenService ebayTokenService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final EncryptionService thisMachine = new EncryptionService(THIS_SECRET);
    private MarketplaceConfigService service;
    private MarketplaceConfig stored;

    @BeforeEach
    void setUp() throws Exception {
        service = new MarketplaceConfigService(repo, thisMachine, objectMapper,
                new AmazonSpApiProperties(), new EbayApiProperties(), new KeepaProperties(),
                lwaTokenService, ebayTokenService);
        stored = MarketplaceConfig.builder()
                .provider(MarketplaceProvider.AMAZON)
                .enabled(true)
                .status("CONNECTED")
                .lastMessage("Connection successful.")
                .lastCheckedAt(Instant.parse("2026-11-20T10:00:00Z"))
                .build();
        when(repo.findByProvider(MarketplaceProvider.AMAZON)).thenReturn(Optional.of(stored));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private String encryptedWith(EncryptionService crypto, Map<String, String> keys) throws Exception {
        return crypto.encrypt(objectMapper.writeValueAsString(keys));
    }

    private static Map<String, String> amazonKeys(String clientId) {
        return Map.of("lwaClientId", clientId, "lwaClientSecret", "secret-1234",
                "lwaRefreshToken", "refresh-5678", "region", "NA");
    }

    @Test
    @DisplayName("keys from another CRYPTO_SECRET show as an error, not the old 'Connected'")
    void unreadableKeysAreReportedAsAnError() throws Exception {
        stored.setEncryptedCredentials(encryptedWith(new EncryptionService(OLD_SECRET), amazonKeys("old-id")));

        MarketplaceStatusResponse status = service.list().get(0);

        assertThat(status.getCode()).isEqualTo("AMAZON");
        assertThat(status.getStatus()).isEqualTo("ERROR");
        assertThat(status.isConfigured()).isFalse();
        assertThat(status.getLastMessage()).isEqualTo(MarketplaceConfigService.UNREADABLE_MESSAGE);
    }

    @Test
    @DisplayName("readable keys keep their tested status")
    void readableKeysKeepTheirStatus() throws Exception {
        stored.setEncryptedCredentials(encryptedWith(thisMachine, amazonKeys("id-1")));

        MarketplaceStatusResponse status = service.list().get(0);

        assertThat(status.getStatus()).isEqualTo("CONNECTED");
        assertThat(status.isConfigured()).isTrue();
        assertThat(status.getLastMessage()).isEqualTo("Connection successful.");
    }

    @Test
    @DisplayName("testing unreadable keys fails instead of testing whatever is loaded")
    void testingUnreadableKeysDoesNotCallAmazon() throws Exception {
        stored.setEncryptedCredentials(encryptedWith(new EncryptionService(OLD_SECRET), amazonKeys("old-id")));

        MarketplaceStatusResponse status = service.testConnection(MarketplaceProvider.AMAZON);

        assertThat(status.getStatus()).isEqualTo("ERROR");
        assertThat(stored.getStatus()).isEqualTo("ERROR");
        verify(lwaTokenService, never()).getAccessToken();
    }

    @Test
    @DisplayName("re-entering the keys replaces them and asks for a new test")
    void reEnteringKeysReplacesThem() throws Exception {
        stored.setEncryptedCredentials(encryptedWith(new EncryptionService(OLD_SECRET), amazonKeys("old-id")));

        MarketplaceStatusResponse status = service.save(MarketplaceProvider.AMAZON,
                MarketplaceConfigRequest.builder().enabled(true).credentials(amazonKeys("new-id")).build());

        assertThat(thisMachine.decrypt(stored.getEncryptedCredentials())).contains("new-id");
        assertThat(status.getStatus()).isEqualTo("CONFIGURED");
        assertThat(status.isConfigured()).isTrue();
    }

    @Test
    @DisplayName("changing working keys drops the old 'Connected' until tested")
    void changedKeysNeedANewTest() throws Exception {
        stored.setEncryptedCredentials(encryptedWith(thisMachine, amazonKeys("id-1")));

        MarketplaceStatusResponse status = service.save(MarketplaceProvider.AMAZON,
                MarketplaceConfigRequest.builder().enabled(true).credentials(Map.of("lwaClientId", "id-2")).build());

        assertThat(status.getStatus()).isEqualTo("CONFIGURED");
        assertThat(status.getLastMessage()).isNull();
    }

    @Test
    @DisplayName("saving with the keys unchanged keeps 'Connected'")
    void unchangedKeysKeepConnected() throws Exception {
        stored.setEncryptedCredentials(encryptedWith(thisMachine, amazonKeys("id-1")));

        MarketplaceStatusResponse status = service.save(MarketplaceProvider.AMAZON,
                MarketplaceConfigRequest.builder().enabled(false).credentials(Map.of()).build());

        assertThat(status.getStatus()).isEqualTo("CONNECTED");
    }
}
