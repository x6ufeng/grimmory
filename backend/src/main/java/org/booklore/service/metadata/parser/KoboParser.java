package org.booklore.service.metadata.parser;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.request.FetchMetadataRequest;
import org.booklore.model.dto.settings.MetadataProviderSettings;
import org.booklore.model.enums.MetadataProvider;
import org.booklore.service.appsettings.AppSettingService;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@RequiredArgsConstructor
@Service
public class KoboParser implements BookParser {

    private static final String BASE_URL = "https://www.kobo.com";
    private static final String DEFAULT_STORE_PATH = "tw/zh";
    private static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_PRODUCT_FETCHES = 5;

    private static final Pattern DIRECT_PRODUCT_URL_PATTERN =
            Pattern.compile("https?://(?:www\\.)?kobo\\.com/[^\\s\"'<>]+/(?:ebook|audiobook)/[^\\s\"'<>?#]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern SERIES_NUMBER_PATTERN =
            Pattern.compile("(?:第\\s*(\\d+(?:\\.\\d+)?)\\s*[集冊卷話]|#(\\d+(?:\\.\\d+)?)|Book\\s*(\\d+(?:\\.\\d+)?))", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper objectMapper;
    private final AppSettingService appSettingService;
    private final HttpClient httpClient;

    @Override
    public boolean isEnabled() {
        return getSettings().map(MetadataProviderSettings.Kobo::isEnabled).orElse(false);
    }

    @Override
    public BookMetadata fetchTopMetadata(Book book, FetchMetadataRequest request) {
        List<BookMetadata> results = fetchMetadata(book, request);
        return results.isEmpty() ? null : results.getFirst();
    }

    @Override
    public List<BookMetadata> fetchMetadata(Book book, FetchMetadataRequest request) {
        if (request == null) {
            return List.of();
        }

        String title = trimToNull(request.getTitle());
        if (title != null) {
            Matcher matcher = DIRECT_PRODUCT_URL_PATTERN.matcher(title);
            if (matcher.find()) {
                BookMetadata direct = fetchProductPage(matcher.group());
                return direct != null ? List.of(direct) : List.of();
            }
        }

        String isbn = ParserUtils.cleanIsbn(trimToNull(request.getIsbn()));
        String author = trimToNull(request.getAuthor());

        if (isbn != null && !isbn.isBlank()) {
            List<BookMetadata> byIsbn = searchAndHydrate(isbn);
            if (!byIsbn.isEmpty()) {
                return boostByAuthor(byIsbn, author);
            }
        }

        String query = null;
        if (title != null && author != null) {
            query = title + " " + author;
        } else if (title != null) {
            query = title;
        } else if (author != null) {
            query = author;
        }
        if (query == null) {
            return List.of();
        }

        List<BookMetadata> results = searchAndHydrate(query);
        if (results.isEmpty() && title != null && author != null) {
            results = searchAndHydrate(title);
        }
        return boostByAuthor(results, author);
    }

    private List<BookMetadata> searchAndHydrate(String query) {
        String storePath = getStorePath();
        URI uri = UriComponentsBuilder.fromUriString(BASE_URL + "/" + storePath + "/search")
                .queryParam("query", query)
                .queryParam("fcmedia", "Book")
                .build()
                .encode()
                .toUri();

        String html = executeGet(uri);
        if (html == null) {
            return List.of();
        }

        List<String> productUrls = parseSearchLinks(html, storePath);
        if (productUrls.isEmpty()) {
            return List.of();
        }

        List<BookMetadata> results = new ArrayList<>();
        for (int i = 0; i < Math.min(MAX_PRODUCT_FETCHES, productUrls.size()); i++) {
            BookMetadata meta = fetchProductPage(productUrls.get(i));
            if (meta != null) {
                results.add(meta);
            }
        }
        return results;
    }

    private BookMetadata fetchProductPage(String productUrl) {
        try {
            String html = executeGet(URI.create(productUrl));
            if (html == null) {
                return null;
            }
            return parseProductPage(html, productUrl);
        } catch (IllegalArgumentException e) {
            log.warn("Invalid Kobo product URL {}: {}", productUrl, e.getMessage());
            return null;
        }
    }

    List<String> parseSearchLinks(String html, String storePath) {
        if (html == null || html.isBlank() || isChallengePage(html)) {
            if (isChallengePage(html)) {
                logChallengeWarning();
            }
            return List.of();
        }

        Document doc = Jsoup.parse(html, BASE_URL);
        String normalizedPath = normalizeStorePath(storePath);
        Pattern linkPattern = Pattern.compile(
                "^/" + Pattern.quote(normalizedPath) + "/(?:ebook|audiobook)/[^/?#]+",
                Pattern.CASE_INSENSITIVE
        );

        Set<String> urls = new LinkedHashSet<>();
        for (Element link : doc.select("a[href]")) {
            String absUrl = link.absUrl("href");
            if (absUrl.isBlank()) {
                continue;
            }
            try {
                URI parsed = URI.create(absUrl);
                String path = parsed.getPath();
                if (path != null && linkPattern.matcher(path).matches()) {
                    urls.add(BASE_URL + path);
                    if (urls.size() >= MAX_PRODUCT_FETCHES) {
                        break;
                    }
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return new ArrayList<>(urls);
    }

    BookMetadata parseProductPage(String html, String productUrl) {
        if (html == null || html.isBlank()) {
            return null;
        }
        if (isChallengePage(html)) {
            logChallengeWarning();
            return null;
        }

        Document doc = Jsoup.parse(html, BASE_URL);
        JsonNode bookNode = findBookJsonLd(doc);
        if (bookNode == null) {
            return null;
        }

        String title = trimToNull(bookNode.path("name").asString(null));
        if (title == null) {
            return null;
        }

        List<String> authors = extractAuthors(bookNode);
        String rawIsbn = ParserUtils.cleanIsbn(trimToNull(bookNode.path("isbn").asString(null)));
        String isbn13 = rawIsbn != null && rawIsbn.length() == 13 ? rawIsbn : null;
        String isbn10 = rawIsbn != null && rawIsbn.length() == 10 ? rawIsbn : null;

        LocalDate publishedDate = parseDate(trimToNull(bookNode.path("datePublished").asString(null)));
        String publisher = extractPublisher(bookNode);
        String description = htmlToPlainText(bookNode.path("description").asString(null));
        String thumbnailUrl = extractImage(bookNode);
        String language = normalizeLanguage(trimToNull(bookNode.path("inLanguage").asString(null)));
        Integer pageCount = parsePageCount(bookNode.path("numberOfPages"));
        Double rating = extractRating(bookNode);

        SeriesInfo seriesInfo = extractSeriesFromDom(doc);

        return BookMetadata.builder()
                .provider(MetadataProvider.Kobo)
                .title(title)
                .authors(authors)
                .publisher(publisher)
                .publishedDate(publishedDate)
                .description(description)
                .isbn13(isbn13)
                .isbn10(isbn10)
                .thumbnailUrl(thumbnailUrl)
                .language(language)
                .pageCount(pageCount)
                .rating(rating)
                .seriesName(seriesInfo != null ? seriesInfo.name() : null)
                .seriesNumber(seriesInfo != null ? seriesInfo.number() : null)
                .externalUrl(productUrl)
                .build();
    }

    static boolean isChallengePage(String html) {
        return html != null && html.toLowerCase(Locale.ROOT).contains("<title>challenged");
    }

    private JsonNode findBookJsonLd(Document doc) {
        Elements scripts = doc.select("script[type=application/ld+json]");
        for (Element script : scripts) {
            String rawJson = script.data();
            if (rawJson == null || rawJson.isBlank()) {
                rawJson = script.html();
            }
            if (rawJson == null || rawJson.isBlank()) {
                continue;
            }
            try {
                JsonNode root = objectMapper.readTree(rawJson);
                JsonNode found = searchBookNode(root);
                if (found != null) {
                    return found;
                }
            } catch (Exception e) {
                log.debug("Failed to parse Kobo JSON-LD block: {}", e.getMessage());
            }
        }
        return null;
    }

    private JsonNode searchBookNode(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                JsonNode found = searchBookNode(child);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (hasBookType(node.path("@type"))) {
            return node;
        }
        JsonNode graph = node.path("@graph");
        if (graph.isArray()) {
            return searchBookNode(graph);
        }
        return null;
    }

    private boolean hasBookType(JsonNode typeNode) {
        if (typeNode.isString()) {
            return isBookTypeString(typeNode.asString(""));
        }
        if (typeNode.isArray()) {
            for (JsonNode t : typeNode) {
                if (isBookTypeString(t.asString(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isBookTypeString(String type) {
        String lower = type.trim().toLowerCase(Locale.ROOT);
        return lower.equals("book") || lower.equals("product") || lower.equals("audiobook");
    }

    private List<String> extractAuthors(JsonNode bookNode) {
        Set<String> authors = new LinkedHashSet<>();
        JsonNode authorNode = bookNode.path("author");
        if (authorNode.isString()) {
            String name = trimToNull(authorNode.asString(null));
            if (name != null) {
                authors.add(name);
            }
        } else if (authorNode.isObject()) {
            String name = trimToNull(authorNode.path("name").asString(null));
            if (name != null) {
                authors.add(name);
            }
        } else if (authorNode.isArray()) {
            for (JsonNode a : authorNode) {
                String name = a.isString()
                        ? trimToNull(a.asString(null))
                        : trimToNull(a.path("name").asString(null));
                if (name != null) {
                    authors.add(name);
                }
            }
        }
        return new ArrayList<>(authors);
    }

    private String extractPublisher(JsonNode bookNode) {
        JsonNode pubNode = bookNode.path("publisher");
        if (pubNode.isString()) {
            return trimToNull(pubNode.asString(null));
        }
        if (pubNode.isObject()) {
            return trimToNull(pubNode.path("name").asString(null));
        }
        return null;
    }

    private String extractImage(JsonNode bookNode) {
        JsonNode imgNode = bookNode.path("image");
        if (imgNode.isString()) {
            return trimToNull(imgNode.asString(null));
        }
        if (imgNode.isObject()) {
            return trimToNull(imgNode.path("url").asString(null));
        }
        if (imgNode.isArray() && !imgNode.isEmpty()) {
            JsonNode first = imgNode.get(0);
            return first.isString()
                    ? trimToNull(first.asString(null))
                    : trimToNull(first.path("url").asString(null));
        }
        return null;
    }

    private Integer parsePageCount(JsonNode pagesNode) {
        if (pagesNode.isInt() || pagesNode.isLong()) {
            int val = pagesNode.asInt();
            return val > 0 ? val : null;
        }
        String text = trimToNull(pagesNode.asString(null));
        if (text != null) {
            try {
                int val = Integer.parseInt(text.replaceAll("\\D+", ""));
                return val > 0 ? val : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private Double extractRating(JsonNode bookNode) {
        JsonNode agg = bookNode.path("aggregateRating");
        if (agg.isMissingNode() || agg.isNull()) {
            return null;
        }
        double val = agg.path("ratingValue").asDouble(0.0);
        if (val <= 0.0) {
            return null;
        }
        return Math.min(val, 5.0);
    }

    private SeriesInfo extractSeriesFromDom(Document doc) {
        Element seriesEl = doc.selectFirst(".series-info, .sequenced-name-prefix, [class*=series]");
        if (seriesEl == null) {
            return null;
        }
        String text = trimToNull(seriesEl.text());
        if (text == null) {
            return null;
        }

        Float number = null;
        Matcher m = SERIES_NUMBER_PATTERN.matcher(text);
        if (m.find()) {
            for (int g = 1; g <= m.groupCount(); g++) {
                if (m.group(g) != null) {
                    try {
                        number = Float.parseFloat(m.group(g));
                    } catch (NumberFormatException ignored) {
                    }
                    break;
                }
            }
        }

        String name = text;
        Element link = seriesEl.selectFirst("a");
        if (link != null && trimToNull(link.text()) != null) {
            name = trimToNull(link.text());
        } else {
            name = trimToNull(SERIES_NUMBER_PATTERN.matcher(text).replaceAll("")
                    .replace("系列", "")
                    .replaceAll("^[\\s:：-]+|[\\s:：-]+$", ""));
        }
        if (name == null) {
            return null;
        }
        return new SeriesInfo(name, number);
    }

    private LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw).toLocalDate();
        } catch (Exception ignored) {
        }
        if (raw.length() >= 10) {
            try {
                return LocalDate.parse(raw.substring(0, 10));
            } catch (Exception ignored) {
            }
        }
        if (raw.matches("\\d{4}")) {
            return LocalDate.of(Integer.parseInt(raw), 1, 1);
        }
        return null;
    }

    private String normalizeLanguage(String raw) {
        if (raw == null) {
            return null;
        }
        String lower = raw.toLowerCase(Locale.ROOT).trim();
        if (lower.startsWith("zh")) {
            return "zh";
        }
        int dash = lower.indexOf('-');
        return dash > 0 ? lower.substring(0, dash) : lower;
    }

    private String htmlToPlainText(String raw) {
        String s = trimToNull(raw);
        if (s == null) {
            return null;
        }
        return trimToNull(Jsoup.parse(s).text());
    }

    private List<BookMetadata> boostByAuthor(List<BookMetadata> results, String author) {
        if (author == null || author.isBlank() || results.size() <= 1) {
            return results;
        }
        String needle = author.toLowerCase(Locale.ROOT).trim();
        return results.stream()
                .sorted(Comparator.comparingInt((BookMetadata m) -> matchesAuthor(m, needle) ? 0 : 1))
                .toList();
    }

    private boolean matchesAuthor(BookMetadata meta, String needle) {
        if (meta.getAuthors() == null) {
            return false;
        }
        return meta.getAuthors().stream()
                .anyMatch(a -> a != null && a.toLowerCase(Locale.ROOT).contains(needle));
    }

    private String executeGet(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", getUserAgent())
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")
                .GET();

        String cookie = getSettings()
                .map(MetadataProviderSettings.Kobo::getCookie)
                .map(KoboParser::trimToNull)
                .orElse(null);
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }

        try {
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response == null) {
                return null;
            }
            int status = response.statusCode();
            if (status == 403 || status == 429 || status == 503 || isChallengePage(response.body())) {
                logChallengeWarning();
                return null;
            }
            if (status < 200 || status >= 300) {
                log.warn("Kobo request {} failed with HTTP {}", uri, status);
                return null;
            }
            return response.body();
        } catch (IOException e) {
            log.warn("Error fetching metadata from Kobo ({}): {}", uri, e.getMessage());
        } catch (InterruptedException e) {
            log.warn("Kobo request interrupted ({}): {}", uri, e.getMessage());
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private void logChallengeWarning() {
        log.warn("Kobo blocked the request with an anti-bot challenge; update Cookie/User-Agent in Kobo provider settings");
    }

    private String getStorePath() {
        String configured = getSettings()
                .map(MetadataProviderSettings.Kobo::getStorePath)
                .map(KoboParser::normalizeStorePath)
                .orElse(null);
        return configured != null ? configured : DEFAULT_STORE_PATH;
    }

    private static String normalizeStorePath(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return DEFAULT_STORE_PATH;
        }
        String normalized = trimmed.replaceAll("^/+|/+$", "");
        return normalized.isEmpty() ? DEFAULT_STORE_PATH : normalized;
    }

    private String getUserAgent() {
        return getSettings()
                .map(MetadataProviderSettings.Kobo::getUserAgent)
                .map(KoboParser::trimToNull)
                .orElse(DEFAULT_USER_AGENT);
    }

    private Optional<MetadataProviderSettings.Kobo> getSettings() {
        var appSettings = appSettingService.getAppSettings();
        if (appSettings == null || appSettings.getMetadataProviderSettings() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(appSettings.getMetadataProviderSettings().getKobo());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    record SeriesInfo(String name, Float number) {
    }
}
