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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@RequiredArgsConstructor
@Service
public class ReadmooParser implements BookParser {

    private static final String DEFAULT_API_BASE = "https://api.readmoo.com";
    private static final String DEFAULT_CLIENT_ID = "76a95762391761d9aa4ca7b4e39dcb8e";
    private static final String USER_AGENT = "Mozilla/5.0 (compatible; GrimmoryReadmooProvider/1.0)";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final long MIN_INTERVAL_MS = 150L;
    private static final int MAX_RESULTS = 10;
    private static final int MAX_HYDRATIONS = 5;
    private static final ZoneOffset TAIPEI_OFFSET = ZoneOffset.ofHours(8);

    private static final Pattern READMOO_BOOK_URL_PATTERN =
            Pattern.compile("(?:https?://)?(?:(?:www|m)\\.)?readmoo\\.com/book/(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern READMOO_BOOK_ID_PATTERN = Pattern.compile("^\\d{15}$");
    private static final Pattern CATEGORY_SPLIT_PATTERN = Pattern.compile("[\\\\/＞>]");
    private static final Pattern NAME_SPLIT_PATTERN = Pattern.compile("[、，,]");

    private final ObjectMapper objectMapper;
    private final AppSettingService appSettingService;
    private final HttpClient httpClient;

    private final Object paceLock = new Object();
    private long lastRequestAtMs = 0L;

    @Override
    public boolean isEnabled() {
        return getSettings().map(MetadataProviderSettings.Readmoo::isEnabled).orElse(false);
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
        String directId = extractDirectBookId(title);
        if (directId != null) {
            BookMetadata direct = lookupBook(directId);
            return direct != null ? List.of(direct) : List.of();
        }

        String isbn = ParserUtils.cleanIsbn(trimToNull(request.getIsbn()));
        String author = trimToNull(request.getAuthor());

        if (isbn != null && !isbn.isBlank()) {
            List<BookMetadata> byIsbn = searchAndHydrate(isbn);
            if (!byIsbn.isEmpty()) {
                return boostByAuthor(byIsbn, author);
            }
        }

        String keyword = null;
        if (title != null && author != null) {
            keyword = title + " " + author;
        } else if (title != null) {
            keyword = title;
        } else if (author != null) {
            keyword = author;
        }
        if (keyword == null) {
            return List.of();
        }

        List<BookMetadata> results = searchAndHydrate(keyword);
        if (results.isEmpty() && title != null && author != null) {
            results = searchAndHydrate(title);
        }
        return boostByAuthor(results, author);
    }

    private List<BookMetadata> searchAndHydrate(String keyword) {
        URI uri = UriComponentsBuilder.fromUriString(DEFAULT_API_BASE + "/v2/books")
                .queryParam("keyword", keyword)
                .queryParam("count", MAX_RESULTS)
                .queryParam("client_id", DEFAULT_CLIENT_ID)
                .build()
                .encode()
                .toUri();

        String body = executeGet(uri);
        if (body == null) {
            return List.of();
        }
        List<BookMetadata> v2Items = parseV2SearchResponse(body);
        if (v2Items.isEmpty()) {
            return List.of();
        }

        List<BookMetadata> hydrated = new ArrayList<>();
        int count = 0;
        for (BookMetadata item : v2Items) {
            if (hydrated.size() >= MAX_RESULTS) {
                break;
            }
            String bookId = extractDirectBookId(item.getExternalUrl());
            if (count < MAX_HYDRATIONS && bookId != null) {
                count++;
                BookMetadata detailed = lookupBook(bookId);
                hydrated.add(detailed != null ? detailed : item);
            } else {
                hydrated.add(item);
            }
        }
        return hydrated;
    }

    private BookMetadata lookupBook(String bookId) {
        URI uri = UriComponentsBuilder.fromUriString(DEFAULT_API_BASE + "/store/v3/books/" + bookId)
                .queryParam("include", "publisher,contributors,categories")
                .queryParam("client_id", DEFAULT_CLIENT_ID)
                .build()
                .toUri();

        String body = executeGet(uri);
        if (body == null) {
            return null;
        }
        V3BookParseResult parsed = parseV3BookResponse(body);
        if (parsed == null || parsed.metadata() == null) {
            return null;
        }

        BookMetadata meta = parsed.metadata();
        if (parsed.inInstallment()) {
            SeriesInfo seriesInfo = fetchInstallment(bookId);
            if (seriesInfo != null) {
                meta = meta.toBuilder()
                        .seriesName(seriesInfo.name())
                        .seriesNumber(seriesInfo.number())
                        .build();
            }
        }
        return meta;
    }

    private SeriesInfo fetchInstallment(String bookId) {
        URI uri = UriComponentsBuilder.fromUriString(DEFAULT_API_BASE + "/store/v3/books/" + bookId + "/installments")
                .queryParam("client_id", DEFAULT_CLIENT_ID)
                .build()
                .toUri();

        String body = executeGet(uri);
        if (body == null) {
            return null;
        }
        return parseInstallmentsResponse(body, bookId);
    }

    List<BookMetadata> parseV2SearchResponse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode data = root.path("data");
            if (!data.isArray()) {
                return List.of();
            }
            List<BookMetadata> results = new ArrayList<>();
            for (JsonNode item : data) {
                if (results.size() >= MAX_RESULTS) {
                    break;
                }
                BookMetadata mapped = mapV2Book(item);
                if (mapped != null) {
                    results.add(mapped);
                }
            }
            return results;
        } catch (Exception e) {
            log.warn("Failed to parse Readmoo v2 search response: {}", e.getMessage());
            return List.of();
        }
    }

    V3BookParseResult parseV3BookResponse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                return null;
            }
            String id = trimToNull(data.path("id").asString(null));
            if (id == null) {
                return null;
            }
            JsonNode included = root.path("included");
            BookMetadata meta = mapV3Book(data, included);
            boolean inInstallment = data.path("attributes").path("in_installment").asBoolean(false);
            return new V3BookParseResult(meta, inInstallment);
        } catch (Exception e) {
            log.warn("Failed to parse Readmoo v3 book response: {}", e.getMessage());
            return null;
        }
    }

    SeriesInfo parseInstallmentsResponse(String json, String bookId) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode data = root.path("data");
            if (!data.isArray()) {
                return null;
            }
            for (JsonNode inst : data) {
                String seriesName = trimToNull(inst.path("attributes").path("title").asString(null));
                if (seriesName == null) {
                    continue;
                }
                JsonNode books = inst.path("relationships").path("books").path("data");
                Float sequence = null;
                if (books.isArray()) {
                    int total = books.size();
                    for (int idx = 0; idx < total; idx++) {
                        String entryId = trimToNull(books.get(idx).path("id").asString(null));
                        if (bookId.equals(entryId)) {
                            sequence = (float) (total - idx);
                            break;
                        }
                    }
                }
                return new SeriesInfo(seriesName, sequence);
            }
        } catch (Exception e) {
            log.warn("Failed to parse Readmoo installments response: {}", e.getMessage());
        }
        return null;
    }

    private BookMetadata mapV2Book(JsonNode b) {
        String id = trimToNull(b.path("id").asString(null));
        String title = trimToNull(b.path("title").asString(null));
        if (id == null || title == null) {
            return null;
        }

        Set<String> authors = new LinkedHashSet<>();
        Set<String> narrators = new LinkedHashSet<>();
        JsonNode contributors = b.path("contributors");
        if (contributors.isArray()) {
            for (JsonNode c : contributors) {
                String name = trimToNull(c.path("name").asString(null));
                if (name == null) {
                    continue;
                }
                String type = c.path("type").asString("");
                if ("E07".equals(type)) {
                    narrators.add(name);
                } else if ("A01".equals(type) || type.isEmpty()) {
                    authors.add(name);
                }
            }
        }
        if (authors.isEmpty()) {
            authors.addAll(splitNames(b.path("author").asString(null)));
        }

        JsonNode covers = b.path("covers");
        String cover = firstNonEmpty(
                covers.path("large").asString(null),
                covers.path("medium").asString(null),
                covers.path("small").asString(null)
        );

        Double rating = parseRawRating(b.path("rating"));
        if (rating != null && (rating <= 0 || rating > 5)) {
            rating = null;
        }

        return BookMetadata.builder()
                .provider(MetadataProvider.Readmoo)
                .title(title)
                .authors(new ArrayList<>(authors))
                .narrator(narrators.isEmpty() ? null : String.join(", ", narrators))
                .publisher(trimToNull(b.path("publisher").asString(null)))
                .publishedDate(parseDate(b.path("publication_date").asString(null)))
                .description(htmlToPlainText(b.path("short_description").asString(null)))
                .thumbnailUrl(cover)
                .rating(rating)
                .externalUrl("https://readmoo.com/book/" + id)
                .build();
    }

    private BookMetadata mapV3Book(JsonNode data, JsonNode included) {
        String id = trimToNull(data.path("id").asString(null));
        JsonNode attrs = data.path("attributes");
        JsonNode rels = data.path("relationships");

        Map<String, String> publishers = new HashMap<>();
        Map<String, String> categoriesMap = new HashMap<>();
        Map<String, String> contributorsMap = new HashMap<>();
        if (included != null && included.isArray()) {
            for (JsonNode inc : included) {
                String incId = trimToNull(inc.path("id").asString(null));
                String name = trimToNull(inc.path("attributes").path("name").asString(null));
                if (incId == null || name == null) {
                    continue;
                }
                switch (inc.path("type").asString("")) {
                    case "publishers" -> publishers.put(incId, name);
                    case "categories" -> categoriesMap.put(incId, name);
                    case "contributors" -> contributorsMap.put(incId, name);
                    default -> {
                    }
                }
            }
        }

        Set<String> authors = new LinkedHashSet<>();
        Set<String> narrators = new LinkedHashSet<>();
        Set<String> fallbackContributors = new LinkedHashSet<>();
        JsonNode contribRefs = rels.path("contributors").path("data");
        if (contribRefs.isArray()) {
            for (JsonNode ref : contribRefs) {
                String name = contributorsMap.get(ref.path("id").asString(""));
                if (name == null) {
                    continue;
                }
                String role = ref.path("meta").path("role").asString("");
                if ("E07".equals(role)) {
                    narrators.add(name);
                } else if ("A01".equals(role)) {
                    authors.add(name);
                } else if (!"B06".equals(role)) {
                    fallbackContributors.add(name);
                }
            }
        }
        if (authors.isEmpty()) {
            if (!fallbackContributors.isEmpty()) {
                authors.addAll(fallbackContributors);
            } else {
                authors.addAll(splitNames(attrs.path("author").asString(null)));
            }
        }

        String publisher = null;
        String pubId = trimToNull(rels.path("publisher").path("data").path("id").asString(null));
        if (pubId != null) {
            publisher = publishers.get(pubId);
        }

        Set<String> categories = new LinkedHashSet<>();
        JsonNode catRefs = rels.path("categories").path("data");
        if (catRefs.isArray()) {
            for (JsonNode ref : catRefs) {
                String name = categoriesMap.get(ref.path("id").asString(""));
                if (name != null) {
                    categories.addAll(splitCategory(name));
                }
            }
        }
        String mainSubject = trimToNull(attrs.path("main_subject").asString(null));
        if (mainSubject != null) {
            categories.addAll(splitCategory(mainSubject));
        }

        JsonNode coverNode = attrs.path("cover");
        String cover = firstNonEmpty(
                coverNode.path("large").path("href").asString(null),
                coverNode.path("medium").path("href").asString(null),
                coverNode.path("small").path("href").asString(null)
        );

        String rawDate = firstNonEmpty(
                attrs.path("publication_date").asString(null),
                attrs.path("available_at").asString(null)
        );
        LocalDate publishedDate = parseDate(rawDate);

        String description = htmlToPlainText(attrs.path("description").asString(null));
        if (description == null) {
            description = htmlToPlainText(attrs.path("short_description").asString(null));
        }

        String rawIsbn = ParserUtils.cleanIsbn(trimToNull(attrs.path("isbn").asString(null)));
        String isbn13 = rawIsbn != null && rawIsbn.length() == 13 ? rawIsbn : null;
        String isbn10 = rawIsbn != null && rawIsbn.length() == 10 ? rawIsbn : null;

        String webpage = trimToNull(attrs.path("urls").path("webpage").asString(null));
        if (webpage == null || (!webpage.startsWith("http://") && !webpage.startsWith("https://"))) {
            webpage = "https://readmoo.com/book/" + id;
        }

        Integer pageCount = null;
        JsonNode countNode = attrs.path("count");
        if ("pages".equalsIgnoreCase(countNode.path("unit").asString("")) && countNode.path("amount").asInt(0) > 0) {
            pageCount = countNode.path("amount").asInt();
        }

        Double rating = null;
        JsonNode ratingNode = attrs.path("aggregate_rating");
        if (ratingNode.path("rating_count").asInt(0) > 0 && ratingNode.path("rating_value").asDouble(0.0) > 0) {
            double rv = ratingNode.path("rating_value").asDouble();
            rating = Math.min(rv, 5.0);
        }

        return BookMetadata.builder()
                .provider(MetadataProvider.Readmoo)
                .title(trimToNull(attrs.path("title").asString(null)))
                .subtitle(trimToNull(attrs.path("subtitle").asString(null)))
                .authors(new ArrayList<>(authors))
                .narrator(narrators.isEmpty() ? null : String.join(", ", narrators))
                .publisher(publisher)
                .publishedDate(publishedDate)
                .description(description)
                .thumbnailUrl(cover)
                .isbn13(isbn13)
                .isbn10(isbn10)
                .categories(categories)
                .language(normalizeLanguage(attrs.path("language").asString(null)))
                .pageCount(pageCount)
                .rating(rating)
                .externalUrl(webpage)
                .build();
    }

    static String extractDirectBookId(String raw) {
        String s = trimToNull(raw);
        if (s == null) {
            return null;
        }
        Matcher urlMatcher = READMOO_BOOK_URL_PATTERN.matcher(s);
        if (urlMatcher.find()) {
            return urlMatcher.group(1);
        }
        if (READMOO_BOOK_ID_PATTERN.matcher(s).matches()) {
            return s;
        }
        return null;
    }

    static LocalDate parseDate(String raw) {
        String s = trimToNull(raw);
        if (s == null || s.length() < 4) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s).withOffsetSameInstant(TAIPEI_OFFSET).toLocalDate();
        } catch (Exception ignored) {
        }
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10));
            } catch (Exception ignored) {
            }
        }
        String yearPrefix = s.substring(0, 4);
        if (yearPrefix.matches("\\d{4}")) {
            return LocalDate.of(Integer.parseInt(yearPrefix), 1, 1);
        }
        return null;
    }

    static String normalizeLanguage(String raw) {
        String code = trimToNull(raw);
        if (code == null) {
            return null;
        }
        return switch (code.toLowerCase(Locale.ROOT)) {
            case "chi", "zho", "chn", "cmn", "zh", "zh-tw", "zh-hant", "zh-cn", "zh-hans" -> "zh";
            case "eng", "en" -> "en";
            case "jpn", "ja" -> "ja";
            case "kor", "ko" -> "ko";
            case "fre", "fra", "fr" -> "fr";
            case "ger", "deu", "de" -> "de";
            case "spa", "es" -> "es";
            case "ita", "it" -> "it";
            case "rus", "ru" -> "ru";
            case "por", "pt" -> "pt";
            default -> code.length() == 2 ? code.toLowerCase(Locale.ROOT) : null;
        };
    }

    private static String htmlToPlainText(String raw) {
        String s = trimToNull(raw);
        if (s == null) {
            return null;
        }
        String text = Jsoup.parse(s).text();
        return trimToNull(text.replace('\u00a0', ' '));
    }

    private static List<String> splitCategory(String raw) {
        String s = trimToNull(raw);
        if (s == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : CATEGORY_SPLIT_PATTERN.split(s)) {
            String trimmed = trimToNull(part);
            if (trimmed != null) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static List<String> splitNames(String raw) {
        String s = trimToNull(raw);
        if (s == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : NAME_SPLIT_PATTERN.split(s)) {
            String trimmed = trimToNull(part);
            if (trimmed != null) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static Double parseRawRating(JsonNode ratingNode) {
        if (ratingNode == null || ratingNode.isMissingNode() || ratingNode.isNull()) {
            return null;
        }
        if (ratingNode.isNumber()) {
            return ratingNode.asDouble();
        }
        String text = trimToNull(ratingNode.asString(null));
        if (text != null) {
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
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

    private void waitPace() {
        synchronized (paceLock) {
            long now = System.currentTimeMillis();
            long elapsed = now - lastRequestAtMs;
            if (lastRequestAtMs > 0 && elapsed < MIN_INTERVAL_MS) {
                try {
                    Thread.sleep(MIN_INTERVAL_MS - elapsed);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            lastRequestAtMs = System.currentTimeMillis();
        }
    }

    private String executeGet(URI uri) {
        waitPace();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response == null) {
                return null;
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("Readmoo request {} failed with HTTP {}", uri, response.statusCode());
                return null;
            }
            return response.body();
        } catch (IOException e) {
            log.warn("Error fetching metadata from Readmoo ({}): {}", uri, e.getMessage());
        } catch (InterruptedException e) {
            log.warn("Readmoo request interrupted ({}): {}", uri, e.getMessage());
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private Optional<MetadataProviderSettings.Readmoo> getSettings() {
        var appSettings = appSettingService.getAppSettings();
        if (appSettings == null || appSettings.getMetadataProviderSettings() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(appSettings.getMetadataProviderSettings().getReadmoo());
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            String trimmed = trimToNull(v);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    record V3BookParseResult(BookMetadata metadata, boolean inInstallment) {
    }

    record SeriesInfo(String name, Float number) {
    }
}
