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
class NeoDbParserTest {

    @Mock
    private AppSettingService appSettingService;

    @Mock
    private HttpClient httpClient;

    private NeoDbParser parser;

    @BeforeEach
    void setUp() {
        parser = new NeoDbParser(new ObjectMapper(), appSettingService, httpClient);
    }

    private void mockSettings(boolean enabled, String baseUrl, String token) {
        AppSettings appSettings = new AppSettings();
        MetadataProviderSettings providerSettings = new MetadataProviderSettings();
        MetadataProviderSettings.NeoDB neodb = new MetadataProviderSettings.NeoDB();
        neodb.setEnabled(enabled);
        neodb.setBaseUrl(baseUrl);
        neodb.setAccessToken(token);
        providerSettings.setNeodb(neodb);
        appSettings.setMetadataProviderSettings(providerSettings);
        when(appSettingService.getAppSettings()).thenReturn(appSettings);
    }

    private String readFixture(String name) throws IOException {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("neodb/" + name)) {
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

        mockSettings(false, "https://neodb.social", null);
        assertThat(parser.isEnabled()).isFalse();

        mockSettings(true, "https://neodb.social", null);
        assertThat(parser.isEnabled()).isTrue();
    }

    @Test
    void fetchMetadata_searchParsesRealFixture() throws Exception {
        mockSettings(true, "https://neodb.social/", null);
        mockHttpResponse("/api/catalog/search", 200, readFixture("search.json"));

        List<BookMetadata> results = parser.fetchMetadata(
                Book.builder().build(),
                FetchMetadataRequest.builder().title("三体").build()
        );

        assertThat(results).isNotEmpty();
        BookMetadata first = results.getFirst();
        assertThat(first.getProvider()).isEqualTo(MetadataProvider.NeoDB);
        assertThat(first.getTitle()).isEqualTo("三体");
        assertThat(first.getAuthors()).contains("Liu Cixin");
        assertThat(first.getPublisher()).isEqualTo("重庆出版社");
        assertThat(first.getPublishedDate()).isEqualTo(LocalDate.of(2008, 1, 1));
        assertThat(first.getIsbn13()).isEqualTo("9787536692930");
        assertThat(first.getPageCount()).isEqualTo(302);
        assertThat(first.getRating()).isEqualTo(4.3);
        assertThat(first.getExternalUrl()).isEqualTo("https://neodb.social/book/7OGqnJkxiQZImAxD9aAgMr");
    }

    @Test
    void fetchMetadata_directUrlLookup() throws Exception {
        mockSettings(true, "https://neodb.social", "secret-token");
        mockHttpResponse("/api/book/7OGqnJkxiQZImAxD9aAgMr", 200, readFixture("book.json"));

        BookMetadata top = parser.fetchTopMetadata(
                Book.builder().build(),
                FetchMetadataRequest.builder().title("https://neodb.social/book/7OGqnJkxiQZImAxD9aAgMr").build()
        );

        assertThat(top).isNotNull();
        assertThat(top.getTitle()).isEqualTo("三体");
        assertThat(top.getSeriesName()).isNotBlank();
    }

    @Test
    void parseBookDetail_handlesIsbn10AndYearOnlyDate() {
        String json = """
                {
                  "id": "https://neodb.social/book/abc123",
                  "title": "Test Book",
                  "author": ["Author A"],
                  "isbn": "012345678X",
                  "release_date": "2020",
                  "rating": 9.0
                }
                """;
        BookMetadata meta = parser.parseBookDetailResponse(json);
        assertThat(meta).isNotNull();
        assertThat(meta.getIsbn10()).isEqualTo("012345678X");
        assertThat(meta.getIsbn13()).isNull();
        assertThat(meta.getPublishedDate()).isEqualTo(LocalDate.of(2020, 1, 1));
        assertThat(meta.getRating()).isEqualTo(4.5);
    }
}
