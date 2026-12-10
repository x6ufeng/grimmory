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
class ReadmooParserTest {

    @Mock
    private AppSettingService appSettingService;

    @Mock
    private HttpClient httpClient;

    private ReadmooParser parser;

    @BeforeEach
    void setUp() {
        parser = new ReadmooParser(new ObjectMapper(), appSettingService, httpClient);
    }

    private void mockSettings(boolean enabled) {
        AppSettings appSettings = new AppSettings();
        MetadataProviderSettings providerSettings = new MetadataProviderSettings();
        MetadataProviderSettings.Readmoo readmoo = new MetadataProviderSettings.Readmoo();
        readmoo.setEnabled(enabled);
        providerSettings.setReadmoo(readmoo);
        appSettings.setMetadataProviderSettings(providerSettings);
        when(appSettingService.getAppSettings()).thenReturn(appSettings);
    }

    private String readFixture(String name) throws IOException {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("readmoo/" + name)) {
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

        mockSettings(false);
        assertThat(parser.isEnabled()).isFalse();

        mockSettings(true);
        assertThat(parser.isEnabled()).isTrue();
    }

    @Test
    void extractDirectBookId_supportsUrlAnd15DigitId() {
        assertThat(ReadmooParser.extractDirectBookId("https://readmoo.com/book/210265274000101?ref=1"))
                .isEqualTo("210265274000101");
        assertThat(ReadmooParser.extractDirectBookId("210265274000101"))
                .isEqualTo("210265274000101");
        assertThat(ReadmooParser.extractDirectBookId("三體")).isNull();
    }

    @Test
    void parseDate_handlesTaipeiOffsetAndYear() {
        // 2024-05-01T16:00:00Z in +08:00 is 2024-05-02
        assertThat(ReadmooParser.parseDate("2024-05-01T16:00:00Z")).isEqualTo(LocalDate.of(2024, 5, 2));
        assertThat(ReadmooParser.parseDate("2023-03-15")).isEqualTo(LocalDate.of(2023, 3, 15));
        assertThat(ReadmooParser.parseDate("2020")).isEqualTo(LocalDate.of(2020, 1, 1));
    }

    @Test
    void fetchMetadata_directLookupHydratesDetailAndInstallments() throws Exception {
        mockSettings(true);
        mockHttpResponse("/store/v3/books/210265274000101?", 200, readFixture("book.json"));
        mockHttpResponse("/store/v3/books/210265274000101/installments", 200, readFixture("installments.json"));

        BookMetadata meta = parser.fetchTopMetadata(
                Book.builder().build(),
                FetchMetadataRequest.builder().title("https://readmoo.com/book/210265274000101").build()
        );

        assertThat(meta).isNotNull();
        assertThat(meta.getProvider()).isEqualTo(MetadataProvider.Readmoo);
        assertThat(meta.getTitle()).contains("三體III");
        assertThat(meta.getSeriesName()).isEqualTo("三體・燙銀簽名書封版");
        assertThat(meta.getSeriesNumber()).isEqualTo(3.0f);
        assertThat(meta.getExternalUrl()).startsWith("https://readmoo.com/book/");
    }

    @Test
    void parseV2SearchResponse_parsesRealFixture() throws Exception {
        List<BookMetadata> items = parser.parseV2SearchResponse(readFixture("search.json"));
        assertThat(items).hasSize(5);
        assertThat(items.getFirst().getProvider()).isEqualTo(MetadataProvider.Readmoo);
        assertThat(items.getFirst().getExternalUrl()).isEqualTo("https://readmoo.com/book/210326890000101");
    }
}
