package org.booklore.service.metadata.parser;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.request.FetchMetadataRequest;
import org.booklore.model.dto.settings.MetadataProviderSettings;
import org.booklore.model.enums.MetadataProvider;
import org.booklore.service.appsettings.AppSettingService;
import org.booklore.util.LanguageNormalizer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Safelist;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kobo Store (kobo.com) metadata provider.
 * <p>
 * kobo.com is protected by Cloudflare bot management which rejects non-browser TLS fingerprints
 * (including java.net.http) with a 403 "Challenged" page. For reliable results run the
 * {@code kobo-fetcher} sidecar and point {@code KOBO_FETCHER_URL} at it; without it the parser
 * falls back to direct requests, which usually get blocked.
 * <p>
 * Data sources:
 * <ul>
 *     <li>Search page ({@code /{cc}/{lang}/search?query=...}): Next.js {@code __NEXT_DATA__} JSON,
 *     {@code props.pageProps.searchResultSSR.Items[].Book}</li>
 *     <li>Product page ({@code /{cc}/{lang}/ebook/{slug}}): schema.org Book JSON embedded in
 *     {@code data-kobo-gizmo-config}, full synopsis, series and contributor markup.
 *     An ISBN search redirects straight to the product page.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KoboParser implements BookParser {

    static final String BASE_URL = "https://www.kobo.com/";
    static final String DEFAULT_STORE = "us/en";
    private static final String COVER_BASE = "https://cdn.kobo.com/book-images/";
    private static final String USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15";
    private static final int MAX_RESULTS = 10;
    private static final int DETAIL_FETCH_LIMIT = 3;
    private static final Pattern STORE_PATTERN = Pattern.compile("^[a-z]{2}/[a-z]{2}$");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("(\\d+(?:[.,]\\d+)?)");
    private static final Pattern COVER_SIZE_PATTERN = Pattern.compile("(book-images/[0-9a-fA-F-]+)/\\d+/\\d+(?:/\\d+)?/(?:True|False)/");
    private static final Pattern NEXT_DATA_PATTERN = Pattern.compile("<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>", Pattern.DOTALL);

    private final ObjectMapper objectMapper;
    private final AppSettingService appSettingService;
    private final HttpClient httpClient;

    @Value("${KOBO_FETCHER_URL:}")
    private String fetcherUrl;

    record Page(int status, String url, String body) {
    }

    void setFetcherUrl(String fetcherUrl) {
        this.fetcherUrl = fetcherUrl;
    }

    // ------------------------------------------------------------------ BookParser

    @Override
    public boolean isEnabled() {
        var settings = getSettings();
        return settings != null && settings.isEnabled();
    }

    @Override
    public BookMetadata fetchTopMetadata(Book book, FetchMetadataRequest request) {
        List<BookMetadata> results = search(request, 1);
        return results.isEmpty() ? null : results.getFirst();
    }

    @Override
    public List<BookMetadata> fetchMetadata(Book book, FetchMetadataRequest request) {
        return search(request, DETAIL_FETCH_LIMIT);
    }

    // ------------------------------------------------------------------ search flow

    List<BookMetadata> search(FetchMetadataRequest request, int detailLimit) {
        String store = getStore();

        String isbn = request.getIsbn() == null ? null : ParserUtils.cleanIsbn(request.getIsbn());
        if (isbn != null && (isbn.length() == 13 || isbn.length() == 10)) {
            log.info("Kobo: searching {} by ISBN {}", store, isbn);
            Page page = fetch(searchUrl(store, isbn));
            if (page != null) {
                BookMetadata product = parseProductPage(page.body(), page.url());
                if (product != null) {
                    return List.of(product);
                }
                // search page instead of redirect: only keep exact ISBN hits
                List<BookMetadata> exact = parseSearchPage(page.body(), store).stream()
                        .filter(m -> isbn.equals(m.getIsbn13()) || isbn.equals(m.getIsbn10()))
                        .toList();
                if (!exact.isEmpty()) {
                    return enrich(exact, detailLimit);
                }
            }
        }

        String title = request.getTitle() == null ? "" : request.getTitle().trim();
        String author = request.getAuthor() == null ? "" : request.getAuthor().trim();
        if (title.isEmpty() && author.isEmpty()) {
            return List.of();
        }

        List<String> queries = new ArrayList<>();
        if (!title.isEmpty() && !author.isEmpty()) queries.add(title + " " + author);
        queries.add(!title.isEmpty() ? title : author);

        for (String query : queries) {
            log.info("Kobo: searching {} for '{}'", store, query);
            Page page = fetch(searchUrl(store, query));
            if (page == null) {
                return List.of();
            }
            BookMetadata product = parseProductPage(page.body(), page.url());
            if (product != null) {
                return List.of(product);
            }
            List<BookMetadata> results = parseSearchPage(page.body(), store);
            if (!results.isEmpty()) {
                return enrich(results.subList(0, Math.min(MAX_RESULTS, results.size())), detailLimit);
            }
        }
        return List.of();
    }

    private List<BookMetadata> enrich(List<BookMetadata> results, int detailLimit) {
        List<BookMetadata> out = new ArrayList<>(results.size());
        for (int i = 0; i < results.size(); i++) {
            BookMetadata summary = results.get(i);
            if (i < detailLimit && summary.getExternalUrl() != null) {
                Page page = fetch(summary.getExternalUrl());
                BookMetadata detail = page == null ? null : parseProductPage(page.body(), page.url());
                out.add(detail != null ? merge(detail, summary) : summary);
            } else {
                out.add(summary);
            }
        }
        return out;
    }

    /** detail wins, summary fills gaps */
    private static BookMetadata merge(BookMetadata d, BookMetadata s) {
        if (d.getTitle() == null) d.setTitle(s.getTitle());
        if (d.getSubtitle() == null) d.setSubtitle(s.getSubtitle());
        if (d.getAuthors() == null || d.getAuthors().isEmpty()) d.setAuthors(s.getAuthors());
        if (d.getPublisher() == null) d.setPublisher(s.getPublisher());
        if (d.getPublishedDate() == null) d.setPublishedDate(s.getPublishedDate());
        if (d.getDescription() == null) d.setDescription(s.getDescription());
        if (d.getSeriesName() == null) {
            d.setSeriesName(s.getSeriesName());
            d.setSeriesNumber(s.getSeriesNumber());
        } else if (d.getSeriesNumber() == null && d.getSeriesName().equals(s.getSeriesName())) {
            d.setSeriesNumber(s.getSeriesNumber());
        }
        if (d.getIsbn13() == null) d.setIsbn13(s.getIsbn13());
        if (d.getIsbn10() == null) d.setIsbn10(s.getIsbn10());
        if (d.getLanguage() == null) d.setLanguage(s.getLanguage());
        if (d.getThumbnailUrl() == null) d.setThumbnailUrl(s.getThumbnailUrl());
        if (d.getExternalUrl() == null) d.setExternalUrl(s.getExternalUrl());
        return d;
    }

    // ------------------------------------------------------------------ parsing

    List<BookMetadata> parseSearchPage(String html, String store) {
        if (html == null) return List.of();
        Matcher m = NEXT_DATA_PATTERN.matcher(html);
        if (!m.find()) return List.of();
        try {
            JsonNode items = objectMapper.readTree(m.group(1))
                    .path("props").path("pageProps").path("searchResultSSR").path("Items");
            List<BookMetadata> out = new ArrayList<>();
            for (JsonNode item : items) {
                JsonNode b = item.path("Book");
                if (b.isMissingNode() || b.isNull()) continue;
                BookMetadata md = fromSearchBook(b, store);
                if (md != null) out.add(md);
            }
            return out;
        } catch (Exception e) {
            log.warn("Kobo: failed to parse search page: {}", e.getMessage());
            return List.of();
        }
    }

    private BookMetadata fromSearchBook(JsonNode b, String store) {
        String title = text(b, "Title");
        String slug = text(b, "Slug");
        if (title == null || slug == null) return null;

        List<String> authors = new ArrayList<>();
        for (JsonNode role : b.path("ContributorRoles")) {
            String name = text(role, "Name");
            String r = text(role, "Role");
            if (name != null && (r == null || r.equalsIgnoreCase("Author")) && !authors.contains(name)) authors.add(name);
        }
        if (authors.isEmpty() && text(b, "Contributors") != null) {
            for (String a : text(b, "Contributors").split(",")) if (!a.isBlank()) authors.add(a.trim());
        }

        String subtitle = text(b, "Subtitle");
        if (subtitle != null && subtitle.equals(title)) subtitle = null;

        Float seriesNumber = null;
        if (b.hasNonNull("SeriesNumberFloat") && b.get("SeriesNumberFloat").isNumber()) {
            seriesNumber = (float) b.get("SeriesNumberFloat").asDouble();
        } else {
            seriesNumber = parseNumber(text(b, "SeriesNumber"));
        }

        String description = text(b, "Description");
        if (description != null) {
            description = cleanHtml(description);
        }

        String imageId = text(b, "ImageId");
        String isbn = text(b, "ISBN");
        return BookMetadata.builder()
                .provider(MetadataProvider.Kobo)
                .title(title)
                .subtitle(subtitle)
                .authors(authors)
                .publisher(text(b, "PublisherName"))
                .publishedDate(parseDate(text(b, "PublicationDate")))
                .description(description)
                .seriesName(text(b, "SeriesName"))
                .seriesNumber(text(b, "SeriesName") != null ? seriesNumber : null)
                .isbn13(isIsbn13(isbn) ? isbn : null)
                .language(normalizeLanguage(text(b, "Language")))
                .thumbnailUrl(imageId != null ? COVER_BASE + imageId + "/" + slug + ".jpg" : null)
                .externalUrl(BASE_URL + store + "/ebook/" + slug)
                .build();
    }

    BookMetadata parseProductPage(String html, String pageUrl) {
        if (html == null) return null;
        if (html.contains("data-testid=\"book-title\"") && html.contains("self.__next_f.push")) {
            BookMetadata md = parseNextProductPage(html, pageUrl);
            if (md != null) return md;
        }
        if (!html.contains("data-kobo-gizmo-config")) return null;
        try {
            Document doc = Jsoup.parse(html, pageUrl == null ? BASE_URL : pageUrl);
            JsonNode book = null;
            for (Element el : doc.select("[data-kobo-gizmo-config]")) {
                String cfg = el.attr("data-kobo-gizmo-config");
                if (!cfg.contains("googleBook")) continue;
                JsonNode node = objectMapper.readTree(cfg).path("googleBook");
                book = node.isValueNode() ? objectMapper.readTree(node.asText()) : node;
                break;
            }
            if (book == null || book.isMissingNode()) return null;
            JsonNode work = book.path("workExample");

            String title = textOf(doc.selectFirst("h1.title.product-field"));
            if (title == null) title = text(book, "name");
            if (title == null) return null;

            String subtitle = textOf(doc.selectFirst(".subtitle.product-field"));
            if (subtitle == null) subtitle = text(work, "alternativeHeadline");
            if (subtitle != null && (subtitle.isBlank() || subtitle.equals(title))) subtitle = null;

            List<String> authors = new ArrayList<>();
            for (Element a : doc.select("span.visible-contributors a")) {
                String n = a.text().trim();
                if (!n.isEmpty() && !authors.contains(n)) authors.add(n);
            }
            if (authors.isEmpty()) {
                JsonNode au = book.path("author");
                if (au.isArray()) {
                    for (JsonNode x : au) if (text(x, "name") != null) authors.add(text(x, "name"));
                } else if (text(au, "name") != null) {
                    authors.add(text(au, "name"));
                }
            }

            String seriesName = null;
            Float seriesNumber = null;
            Element series = doc.selectFirst("span.series.product-field");
            if (series != null) {
                Element nameEl = series.selectFirst("span.product-sequence-field a");
                seriesName = nameEl != null ? nameEl.text().trim() : null;
                Element prefix = series.selectFirst("span.sequenced-name-prefix");
                if (prefix != null) seriesNumber = parseNumber(prefix.text());
                if (seriesName != null && seriesName.isEmpty()) seriesName = null;
            }

            String description = null;
            Element synopsis = doc.selectFirst("div[data-full-synopsis]");
            if (synopsis != null) description = cleanHtml(synopsis.html());
            if (description == null || description.isBlank()) description = text(work, "description");

            Set<String> categories = new LinkedHashSet<>();
            for (JsonNode g : book.path("genre")) if (!g.asText().isBlank()) categories.add(g.asText().trim());

            String publisher = text(book.path("publisher"), "name");
            String isbn = text(work, "isbn");
            Integer pages = book.hasNonNull("numberOfPages") && book.get("numberOfPages").canConvertToInt()
                    ? book.get("numberOfPages").asInt() : null;
            if (pages != null && pages <= 0) pages = null;

            String cover = text(work, "image");
            if (cover == null) cover = doc.select("meta[property=og:image]").attr("content");
            cover = cover == null || cover.isBlank() ? null : COVER_SIZE_PATTERN.matcher(cover).replaceFirst("$1/");

            String url = doc.select("meta[property=og:url]").attr("content");
            if (url.isBlank()) url = text(book, "url");
            if (url == null && pageUrl != null) url = pageUrl.replaceFirst("\\?.*$", "");

            return BookMetadata.builder()
                    .provider(MetadataProvider.Kobo)
                    .title(title)
                    .subtitle(subtitle)
                    .authors(authors)
                    .publisher(publisher)
                    .publishedDate(parseDate(text(work, "datePublished")))
                    .description(description)
                    .seriesName(seriesName)
                    .seriesNumber(seriesName != null ? seriesNumber : null)
                    .isbn13(isIsbn13(isbn) ? isbn : null)
                    .pageCount(pages)
                    .language(normalizeLanguage(text(book, "inLanguage")))
                    .categories(categories)
                    .thumbnailUrl(cover)
                    .externalUrl(url)
                    .build();
        } catch (Exception e) {
            log.warn("Kobo: failed to parse product page {}: {}", pageUrl, e.getMessage());
            return null;
        }
    }

    /**
     * New (Next.js app router) product page layout, rolled out first on the Japanese store.
     * Book data lives in the RSC payload pushed via {@code self.__next_f.push([1,"..."])} under "itemDetails".
     */
    BookMetadata parseNextProductPage(String html, String pageUrl) {
        try {
            Document doc = Jsoup.parse(html, pageUrl == null ? BASE_URL : pageUrl);
            StringBuilder payload = new StringBuilder();
            for (Element script : doc.select("script")) {
                String js = script.data();
                int from = 0;
                while ((from = js.indexOf("self.__next_f.push(", from)) >= 0) {
                    int start = from + "self.__next_f.push(".length();
                    int end = matchingBracket(js, start);
                    from = start;
                    if (end < 0) break;
                    JsonNode chunk = objectMapper.readTree(js.substring(start, end + 1));
                    if (chunk.isArray() && chunk.size() > 1 && chunk.get(0).asInt() == 1) payload.append(chunk.get(1).asText());
                    from = end;
                }
            }
            String data = payload.toString();
            java.util.Map<String, String> textRows = textRows(data);
            JsonNode details = null;
            int idx = 0;
            while ((idx = data.indexOf("\"itemDetails\":", idx)) >= 0) {
                int start = idx + "\"itemDetails\":".length();
                while (start < data.length() && Character.isWhitespace(data.charAt(start))) start++;
                int end = matchingBracket(data, start);
                idx = start;
                if (end < 0) continue;
                JsonNode n = objectMapper.readTree(data.substring(start, end + 1));
                if (n.path("metadata").isObject()) {
                    details = n;
                    break;
                }
            }
            if (details == null) return null;
            JsonNode meta = details.path("metadata");

            String title = resolve(text(meta, "title"), textRows);
            if (title == null) title = textOf(doc.selectFirst("h1[data-testid=book-title]"));
            if (title == null) return null;
            String subtitle = resolve(text(meta, "subtitle"), textRows);
            if (subtitle != null && subtitle.equals(title)) subtitle = null;

            List<String> authors = new ArrayList<>();
            for (JsonNode c : details.path("contributors")) {
                String name = text(c, "name");
                String type = text(c, "type");
                if (name != null && (type == null || type.equalsIgnoreCase("Author")) && !authors.contains(name)) authors.add(name);
            }
            if (authors.isEmpty()) {
                for (Element a : doc.select("div[data-testid=book-metadata-details] a[href*=/author/]")) {
                    String n = a.text().trim();
                    if (!n.isEmpty() && !authors.contains(n)) authors.add(n);
                }
            }

            JsonNode series = meta.path("series");
            String seriesName = text(series, "name");
            Float seriesNumber = seriesName != null ? parseNumber(text(series, "number")) : null;

            String description = resolve(text(meta, "description"), textRows);
            if (description != null) description = cleanHtml(description);

            String locale = doc.select("html").attr("lang").toLowerCase(Locale.ROOT);
            Set<String> categories = new LinkedHashSet<>();
            for (JsonNode path : details.path("browseCategories")) {
                for (JsonNode cat : path.path("categories")) {
                    String n = localisedName(cat.path("name"), locale);
                    if (n != null) categories.add(n);
                }
            }

            String isbn = text(meta, "isbn");
            JsonNode image = meta.path("image");
            String cover = null;
            if (text(image, "imageId") != null && text(image, "imageFile") != null) {
                cover = COVER_BASE + text(image, "imageId") + "/" + text(image, "imageFile");
            }
            // canonical link is lower-cased, slugs are case sensitive: prefer the URL we actually fetched
            String url = pageUrl != null ? pageUrl.replaceFirst("\\?.*$", "") : "";
            if (url.isBlank()) url = doc.select("link[rel=canonical]").attr("href");

            return BookMetadata.builder()
                    .provider(MetadataProvider.Kobo)
                    .title(title)
                    .subtitle(subtitle)
                    .authors(authors)
                    .publisher(text(details.path("publisher"), "publisher"))
                    .publishedDate(parseDate(text(meta, "publicationDate")))
                    .description(description)
                    .seriesName(seriesName)
                    .seriesNumber(seriesNumber)
                    .isbn13(isIsbn13(isbn) ? isbn : null)
                    .language(normalizeLanguage(text(meta, "languageCode")))
                    .categories(categories)
                    .thumbnailUrl(cover)
                    .externalUrl(url.isBlank() ? null : url)
                    .build();
        } catch (Exception e) {
            log.warn("Kobo: failed to parse new-layout product page {}: {}", pageUrl, e.getMessage());
            return null;
        }
    }

    /** RSC text rows look like {@code <hex id>:T<hex byte length>,<text>} and are referenced as "$<id>". */
    private static java.util.Map<String, String> textRows(String payload) {
        java.util.Map<String, String> rows = new java.util.HashMap<>();
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        int pos = 0;
        while (pos < data.length) {
            int p = pos;
            while (p < data.length && Character.digit(data[p], 16) >= 0) p++;
            if (p > pos && p + 1 < data.length && data[p] == ':' && data[p + 1] == 'T') {
                int q = p + 2;
                while (q < data.length && Character.digit(data[q], 16) >= 0) q++;
                if (q > p + 2 && q < data.length && data[q] == ',') {
                    int len = Integer.parseInt(new String(data, p + 2, q - p - 2, StandardCharsets.US_ASCII), 16);
                    int end = Math.min(data.length, q + 1 + len);
                    rows.put(new String(data, pos, p - pos, StandardCharsets.US_ASCII), new String(data, q + 1, end - q - 1, StandardCharsets.UTF_8));
                    pos = end;
                    continue;
                }
            }
            int nl = pos;
            while (nl < data.length && data[nl] != '\n') nl++;
            pos = nl + 1;
        }
        return rows;
    }

    private static String resolve(String value, java.util.Map<String, String> rows) {
        if (value == null || !value.startsWith("$")) return value;
        if (value.startsWith("$$")) return value.substring(1);
        String v = rows.get(value.substring(1));
        return v == null || v.isBlank() ? null : v;
    }

    private static String localisedName(JsonNode name, String locale) {
        JsonNode tr = name.path("translations");
        String lang = locale.contains("-") ? locale.substring(0, locale.indexOf('-')) : locale;
        java.util.Map<String, String> lower = new java.util.LinkedHashMap<>();
        for (var e : tr.properties()) {
            if (!e.getValue().asText().isBlank()) lower.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().asText());
        }
        if (!locale.isEmpty() && lower.containsKey(locale)) return lower.get(locale);
        if (!lang.isEmpty() && lower.containsKey(lang)) return lower.get(lang);
        for (var e : lower.entrySet()) if (!lang.isEmpty() && e.getKey().startsWith(lang + "-")) return e.getValue();
        return text(name, "default");
    }

    /** index of the bracket closing the JSON array/object starting at {@code start}, string-aware; -1 if none */
    static int matchingBracket(String s, int start) {
        if (start >= s.length() || (s.charAt(start) != '[' && s.charAt(start) != '{')) return -1;
        int depth = 0;
        boolean inString = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\\') i++;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                if (--depth == 0) return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ http

    Page fetch(String url) {
        String lang = getStore().substring(3);
        try {
            HttpRequest request;
            boolean viaFetcher = fetcherUrl != null && !fetcherUrl.isBlank();
            if (viaFetcher) {
                String base = fetcherUrl.endsWith("/") ? fetcherUrl.substring(0, fetcherUrl.length() - 1) : fetcherUrl;
                request = HttpRequest.newBuilder(URI.create(base + "/fetch?url=" + URLEncoder.encode(url, StandardCharsets.UTF_8)
                                + "&lang=" + URLEncoder.encode(lang, StandardCharsets.UTF_8)))
                        .timeout(Duration.ofSeconds(90))
                        .GET().build();
            } else {
                request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        .header("Accept-Language", lang + ";q=1.0, en;q=0.5")
                        .GET().build();
            }
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status != 200) {
                if (status == 403) {
                    log.warn("Kobo: {} answered 403 (Cloudflare challenge) for {}. {}", viaFetcher ? "kobo-fetcher" : "kobo.com", url,
                            viaFetcher ? "Try KOBO_PROXY on the fetcher or another IP." : "Set KOBO_FETCHER_URL to a running kobo-fetcher sidecar.");
                } else {
                    log.warn("Kobo: HTTP {} for {}", status, url);
                }
                return null;
            }
            String finalUrl = viaFetcher
                    ? response.headers().firstValue("X-Final-Url").orElse(url)
                    : response.uri().toString();
            return new Page(status, finalUrl, response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("Kobo: request failed for {}: {}", url, e.getMessage());
            return null;
        }
    }

    static String searchUrl(String store, String query) {
        return BASE_URL + store + "/search?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8).replace("+", "%20") + "&fcmedia=Book";
    }

    // ------------------------------------------------------------------ helpers

    private MetadataProviderSettings.Kobo getSettings() {
        var app = appSettingService.getAppSettings();
        if (app == null || app.getMetadataProviderSettings() == null) return null;
        return app.getMetadataProviderSettings().getKobo();
    }

    String getStore() {
        var s = getSettings();
        String store = s == null || s.getStore() == null ? "" : s.getStore().trim().toLowerCase(Locale.ROOT);
        return STORE_PATTERN.matcher(store).matches() ? store : DEFAULT_STORE;
    }

    private static String textOf(Element el) {
        if (el == null) return null;
        String t = el.text().trim();
        return t.isEmpty() ? null : t;
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || v.isMissingNode()) return null;
        String t = v.asText();
        return t == null || t.isBlank() ? null : t.trim();
    }

    private static String cleanHtml(String html) {
        String cleaned = Jsoup.clean(html, Safelist.basic()).trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static Float parseNumber(String s) {
        if (s == null) return null;
        Matcher m = NUMBER_PATTERN.matcher(s);
        if (!m.find()) return null;
        try {
            return Float.parseFloat(m.group(1).replace(',', '.'));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isIsbn13(String s) {
        return s != null && s.matches("97[89]\\d{10}");
    }

    private static String normalizeLanguage(String lang) {
        if (lang == null) return null;
        try {
            String n = LanguageNormalizer.normalize(lang);
            return n != null ? n : lang.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return lang.toLowerCase(Locale.ROOT);
        }
    }

    private static LocalDate parseDate(String s) {
        if (s == null) return null;
        try {
            return OffsetDateTime.parse(s).toLocalDate();
        } catch (DateTimeParseException e) {
            try {
                return LocalDate.parse(s.substring(0, Math.min(10, s.length())));
            } catch (Exception ex) {
                return null;
            }
        }
    }
}
