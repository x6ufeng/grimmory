package org.booklore.service.metadata.parser;

import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.request.FetchMetadataRequest;
import org.booklore.model.dto.settings.AppSettings;
import org.booklore.model.dto.settings.MetadataProviderSettings;
import org.booklore.model.enums.MetadataProvider;
import org.booklore.service.appsettings.AppSettingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KoboParserTest {

    @Mock
    private AppSettingService appSettingService;

    private KoboParser parser;

    private static final String SEARCH_HTML = """
            <html><body><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"searchResultSSR":{"Items":[
              {"Book":{"Title":"Dune","Subtitle":"Book One","Contributors":"Frank Herbert",
                "ContributorRoles":[{"Name":"Frank Herbert","Role":"Author"},{"Name":"Someone","Role":"Translator"}],
                "SeriesName":"Dune","SeriesNumber":"1","SeriesNumberFloat":1,"ISBN":"9781101658055",
                "PublicationDate":"2003-08-26T00:00:00.0000000Z","Language":"en","PublisherName":"Penguin",
                "Description":"\\u003cp\\u003e\\u003cstrong\\u003eClassic\\u003c/strong\\u003e masterpiece\\u003c/p\\u003e\\u003cscript\\u003ex\\u003c/script\\u003e",
                "ImageId":"2bd0e164-5c02-4e40-a43a-17d2fd5451b7","Slug":"dune-2"}},
              {"Book":{"Title":"Kobo only","Contributors":"A, B","ISBN":"4310000054088","Slug":"x"}}
            ]}}}}</script></body></html>
            """;

    private static final String PRODUCT_HTML = """
            <html lang="zh-tw"><head>
            <meta property="og:url" content="https://www.kobo.com/tw/zh/ebook/abc" />
            <meta property="og:image" content="https://cdn.kobo.com/book-images/0f3446a0-1c35-4c36-a0d7-a4f6e48151a0/1200/1200/False/abc.jpg" />
            </head><body>
            <h1 class="title product-field">三體</h1>
            <span class="visible-contributors"><a href="/tw/zh/author/x">劉慈欣</a></span>
            <span class="series product-field"><span class="sequenced-name-prefix">第 2 集 - </span><span class="product-sequence-field"><a href="/s">地球往事</a></span></span>
            <div data-full-synopsis=""><p>人類不斷向宇宙發出訊號</p></div>
            <div data-kobo-gizmo-config='{"googleBook":"{\\"@type\\": \\"Book\\", \\"name\\": \\"三體\\", \\"genre\\": [\\"科幻小說與奇幻小說\\", \\"幻想\\"], \\"inLanguage\\": \\"zh\\", \\"numberOfPages\\": 412, \\"publisher\\": {\\"name\\": \\"城邦出版集團\\"}, \\"workExample\\": {\\"isbn\\": \\"9789862626078\\", \\"datePublished\\": \\"2023-03-07T00:00:00Z\\", \\"alternativeHeadline\\": \\"\\", \\"image\\": \\"https://cdn.kobo.com/book-images/0f3446a0-1c35-4c36-a0d7-a4f6e48151a0/180/1000/False/abc.jpg\\"}}"}'></div>
            </body></html>
            """;

    @BeforeEach
    void setUp() {
        parser = new KoboParser(new ObjectMapper(), appSettingService, HttpClient.newHttpClient());
        mockSettings(true, "tw/zh");
    }

    private void mockSettings(boolean enabled, String store) {
        AppSettings appSettings = new AppSettings();
        MetadataProviderSettings providerSettings = new MetadataProviderSettings();
        MetadataProviderSettings.Kobo kobo = new MetadataProviderSettings.Kobo();
        kobo.setEnabled(enabled);
        kobo.setStore(store);
        providerSettings.setKobo(kobo);
        appSettings.setMetadataProviderSettings(providerSettings);
        when(appSettingService.getAppSettings()).thenReturn(appSettings);
    }

    @Test
    void enabledAndStoreFromSettings() {
        assertThat(parser.isEnabled()).isTrue();
        assertThat(parser.getStore()).isEqualTo("tw/zh");
        mockSettings(false, "../evil");
        assertThat(parser.isEnabled()).isFalse();
        assertThat(parser.getStore()).isEqualTo("us/en");
    }

    @Test
    void searchUrlEncodesQuery() {
        assertThat(KoboParser.searchUrl("tw/zh", "三體 劉慈欣"))
                .isEqualTo("https://www.kobo.com/tw/zh/search?query=%E4%B8%89%E9%AB%94%20%E5%8A%89%E6%85%88%E6%AC%A3&fcmedia=Book");
    }

    @Test
    void parsesSearchPage() {
        List<BookMetadata> results = parser.parseSearchPage(SEARCH_HTML, "us/en");
        assertThat(results).hasSize(2);
        BookMetadata dune = results.getFirst();
        assertThat(dune.getProvider()).isEqualTo(MetadataProvider.Kobo);
        assertThat(dune.getTitle()).isEqualTo("Dune");
        assertThat(dune.getSubtitle()).isEqualTo("Book One");
        assertThat(dune.getAuthors()).containsExactly("Frank Herbert");
        assertThat(dune.getSeriesName()).isEqualTo("Dune");
        assertThat(dune.getSeriesNumber()).isEqualTo(1f);
        assertThat(dune.getIsbn13()).isEqualTo("9781101658055");
        assertThat(dune.getPublishedDate()).isEqualTo(LocalDate.of(2003, 8, 26));
        assertThat(dune.getPublisher()).isEqualTo("Penguin");
        assertThat(dune.getDescription()).contains("<strong>Classic</strong>").doesNotContain("script");
        assertThat(dune.getThumbnailUrl()).isEqualTo("https://cdn.kobo.com/book-images/2bd0e164-5c02-4e40-a43a-17d2fd5451b7/dune-2.jpg");
        assertThat(dune.getExternalUrl()).isEqualTo("https://www.kobo.com/us/en/ebook/dune-2");

        BookMetadata other = results.get(1);
        assertThat(other.getIsbn13()).isNull(); // Kobo-internal id, not an ISBN
        assertThat(other.getAuthors()).containsExactly("A", "B");
    }

    @Test
    void parsesProductPage() {
        BookMetadata md = parser.parseProductPage(PRODUCT_HTML, "https://www.kobo.com/tw/zh/ebook/abc?sId=1");
        assertThat(md).isNotNull();
        assertThat(md.getTitle()).isEqualTo("三體");
        assertThat(md.getSubtitle()).isNull();
        assertThat(md.getAuthors()).containsExactly("劉慈欣");
        assertThat(md.getSeriesName()).isEqualTo("地球往事");
        assertThat(md.getSeriesNumber()).isEqualTo(2f);
        assertThat(md.getIsbn13()).isEqualTo("9789862626078");
        assertThat(md.getPublisher()).isEqualTo("城邦出版集團");
        assertThat(md.getPublishedDate()).isEqualTo(LocalDate.of(2023, 3, 7));
        assertThat(md.getPageCount()).isEqualTo(412);
        assertThat(md.getCategories()).containsExactly("科幻小說與奇幻小說", "幻想");
        assertThat(md.getDescription()).isEqualTo("<p>人類不斷向宇宙發出訊號</p>");
        assertThat(md.getThumbnailUrl()).isEqualTo("https://cdn.kobo.com/book-images/0f3446a0-1c35-4c36-a0d7-a4f6e48151a0/abc.jpg");
        assertThat(md.getExternalUrl()).isEqualTo("https://www.kobo.com/tw/zh/ebook/abc");
    }

    @Test
    void parsesNewLayoutProductPage() throws Exception {
        ObjectMapper om = new ObjectMapper();
        String desc = "<p>十八年という歳月</p>";
        String textRow = "3a:T" + Integer.toHexString(desc.getBytes(java.nio.charset.StandardCharsets.UTF_8).length) + "," + desc;
        String row = "4:[\"$\",\"div\",null,{\"itemDetails\":{\"metadata\":{\"title\":\"ノルウェイの森\",\"isbn\":\"9784062748681\","
                + "\"publicationDate\":\"2018-12-07T00:00:00.0000000Z\",\"languageCode\":\"ja\",\"description\":\"$3a\","
                + "\"series\":{\"name\":\"ノルウェイの森\",\"number\":\"1\"},"
                + "\"image\":{\"imageId\":\"3a929b47-d873-4324-875c-88955c50db98\",\"imageFile\":\"0EUtO.jpg\"}},"
                + "\"publisher\":{\"publisher\":\"講談社\"},"
                + "\"contributors\":[{\"name\":\"村上春樹\",\"type\":\"Author\"},{\"name\":\"X\",\"type\":\"Illustrator\"}],"
                + "\"browseCategories\":[{\"categories\":[{\"name\":{\"default\":\"Fiction & Literature\",\"translations\":{\"ja-JP\":\"小説・文学\"}}}]}]}}]\n";
        String html = "<html lang=\"ja-JP\"><head><link rel=\"canonical\" href=\"https://www.kobo.com/jp/ja/ebook/0EUtO\"></head><body>"
                + "<h1 data-testid=\"book-title\">ノルウェイの森</h1>"
                + "<script>self.__next_f.push(" + om.writeValueAsString(List.of(1, textRow)) + ")</script>"
                + "<script>self.__next_f.push(" + om.writeValueAsString(List.of(1, row)) + ")</script>"
                + "</body></html>";
        BookMetadata md = parser.parseProductPage(html, "https://www.kobo.com/jp/ja/ebook/0EUtO?sId=1");
        assertThat(md).isNotNull();
        assertThat(md.getTitle()).isEqualTo("ノルウェイの森");
        assertThat(md.getAuthors()).containsExactly("村上春樹");
        assertThat(md.getIsbn13()).isEqualTo("9784062748681");
        assertThat(md.getPublisher()).isEqualTo("講談社");
        assertThat(md.getSeriesName()).isEqualTo("ノルウェイの森");
        assertThat(md.getSeriesNumber()).isEqualTo(1f);
        assertThat(md.getDescription()).isEqualTo(desc);
        assertThat(md.getCategories()).containsExactly("小説・文学");
        assertThat(md.getLanguage()).isEqualTo("ja");
        assertThat(md.getThumbnailUrl()).isEqualTo("https://cdn.kobo.com/book-images/3a929b47-d873-4324-875c-88955c50db98/0EUtO.jpg");
        assertThat(md.getExternalUrl()).isEqualTo("https://www.kobo.com/jp/ja/ebook/0EUtO");
        assertThat(parser.parseProductPage(html, null).getExternalUrl()).isEqualTo("https://www.kobo.com/jp/ja/ebook/0EUtO");
    }

    @Test
    void nonProductPageReturnsNull() {
        assertThat(parser.parseProductPage(SEARCH_HTML, null)).isNull();
        assertThat(parser.parseProductPage("<html>Challenged | Kobo.com</html>", null)).isNull();
    }

    /**
     * Live test against kobo.com. Run with:
     * KOBO_LIVE_TEST=1 KOBO_FETCHER_URL=http://localhost:8191 ./gradlew test --tests '*KoboParserTest*'
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "KOBO_LIVE_TEST", matches = "1")
    void liveSearch() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build();
        parser = new KoboParser(new ObjectMapper(), appSettingService, client);
        parser.setFetcherUrl(System.getenv("KOBO_FETCHER_URL"));

        record Sample(String store, String isbn, String title, String author) {}
        List<Sample> samples = List.of(
                new Sample("us/en", "9781101658055", null, null),
                new Sample("us/en", null, "Project Hail Mary", "Andy Weir"),
                new Sample("tw/zh", null, "三體", "劉慈欣"),
                new Sample("tw/zh", "9789862626078", null, null),
                new Sample("jp/ja", null, "ノルウェイの森", "村上春樹")
        );
        for (Sample s : samples) {
            mockSettings(true, s.store());
            FetchMetadataRequest req = FetchMetadataRequest.builder().isbn(s.isbn()).title(s.title()).author(s.author()).build();
            List<BookMetadata> results = parser.fetchMetadata(null, req);
            System.out.println("=== " + s + " -> " + results.size() + " results");
            results.stream().limit(3).forEach(m -> System.out.println("  title=" + m.getTitle() + " | subtitle=" + m.getSubtitle()
                    + " | authors=" + m.getAuthors() + " | series=" + m.getSeriesName() + " #" + m.getSeriesNumber()
                    + " | isbn=" + m.getIsbn13() + " | publisher=" + m.getPublisher() + " | date=" + m.getPublishedDate()
                    + " | lang=" + m.getLanguage() + " | pages=" + m.getPageCount() + " | categories=" + m.getCategories()
                    + " | cover=" + m.getThumbnailUrl() + " | url=" + m.getExternalUrl()
                    + " | desc=" + (m.getDescription() == null ? null : m.getDescription().substring(0, Math.min(80, m.getDescription().length())))));
            assertThat(results).isNotEmpty();
        }
    }
}
