package org.booklore.service.metadata.parser;

import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.request.FetchMetadataRequest;
import org.booklore.model.dto.settings.AppSettings;
import org.booklore.model.dto.settings.MetadataProviderSettings;
import org.booklore.model.enums.MetadataProvider;
import org.booklore.service.appsettings.AppSettingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KoboParserTest {

    @Mock
    private AppSettingService appSettingService;

    @Mock
    private HttpClient httpClient;

    private KoboParser parser;

    @BeforeEach
    void setUp() {
        parser = new KoboParser(new ObjectMapper(), appSettingService, httpClient);
    }

    private void mockSettings(boolean enabled, String storePath, String cookie, String userAgent) {
        AppSettings appSettings = new AppSettings();
        MetadataProviderSettings providerSettings = new MetadataProviderSettings();
        MetadataProviderSettings.Kobo kobo = new MetadataProviderSettings.Kobo();
        kobo.setEnabled(enabled);
        kobo.setStorePath(storePath);
        kobo.setCookie(cookie);
        kobo.setUserAgent(userAgent);
        providerSettings.setKobo(kobo);
        appSettings.setMetadataProviderSettings(providerSettings);
        when(appSettingService.getAppSettings()).thenReturn(appSettings);
    }

    private String readFixture(String name) throws IOException {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("kobo/" + name)) {
            assertThat(is).isNotNull();
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private void mockHttpResponse(String urlContains, int status, String body) throws Exception {
        HttpResponse<String> response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(httpClient.send(argThat(req -> req != null && req.uri().toString().contains(urlContains)), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response);
    }

    @Test
    void isEnabled_falseWhenNullOrDisabled() {
        when(appSettingService.getAppSettings()).thenReturn(null);
        assertThat(parser.isEnabled()).isFalse();

        mockSettings(false, "tw/zh", null, null);
        assertThat(parser.isEnabled()).isFalse();

        mockSettings(true, "tw/zh", "kobo_session=abc", "CustomUA/1.0");
        assertThat(parser.isEnabled()).isTrue();
    }

    @Test
    void fetchMetadata_searchAndParseProductPage() throws Exception {
        mockSettings(true, "tw/zh", "session=xyz", "Mozilla/5.0");
        mockHttpResponse("/tw/zh/search", 200, readFixture("search.html"));
        mockHttpResponse("/tw/zh/ebook/the-three-body-problem-1", 200, readFixture("product.html"));
        mockHttpResponse("/tw/zh/audiobook/the-dark-forest-audio", 404, "");

        List<BookMetadata> results = parser.fetchMetadata(
                Book.builder().build(),
                FetchMetadataRequest.builder().title("三體").build()
        );

        assertThat(results).hasSize(1);
        BookMetadata meta = results.getFirst();
        assertThat(meta.getProvider()).isEqualTo(MetadataProvider.Kobo);
        assertThat(meta.getTitle()).isEqualTo("三體");
        assertThat(meta.getAuthors()).containsExactly("劉慈欣");
        assertThat(meta.getIsbn13()).isEqualTo("9789862720318");
        assertThat(meta.getPublisher()).isEqualTo("貓頭鷹");
        assertThat(meta.getPublishedDate()).isEqualTo(LocalDate.of(2011, 8, 31));
        assertThat(meta.getDescription()).isEqualTo("地球往事三部曲第一部。");
        assertThat(meta.getLanguage()).isEqualTo("zh");
        assertThat(meta.getPageCount()).isEqualTo(384);
        assertThat(meta.getRating()).isEqualTo(4.6);
        assertThat(meta.getSeriesName()).isEqualTo("地球往事");
        assertThat(meta.getSeriesNumber()).isEqualTo(1.0f);
        assertThat(meta.getExternalUrl()).isEqualTo("https://www.kobo.com/tw/zh/ebook/the-three-body-problem-1");
    }

    @Test
    void fetchMetadata_returnsEmptyOnChallengePage() throws Exception {
        mockSettings(true, "tw/zh", null, null);
        mockHttpResponse("/tw/zh/search", 403, readFixture("challenged.html"));

        List<BookMetadata> results = parser.fetchMetadata(
                Book.builder().build(),
                FetchMetadataRequest.builder().title("三體").build()
        );

        assertThat(results).isEmpty();
    }

    @Test
    void fetchMetadata_directUrlLookup() throws Exception {
        mockSettings(true, "tw/zh", "session=xyz", null);
        mockHttpResponse("/tw/zh/ebook/the-three-body-problem-1", 200, readFixture("product.html"));

        BookMetadata meta = parser.fetchTopMetadata(
                Book.builder().build(),
                FetchMetadataRequest.builder().title("https://www.kobo.com/tw/zh/ebook/the-three-body-problem-1").build()
        );

        assertThat(meta).isNotNull();
        assertThat(meta.getTitle()).isEqualTo("三體");
    }
}
