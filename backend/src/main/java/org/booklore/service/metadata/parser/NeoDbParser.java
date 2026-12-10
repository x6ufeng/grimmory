package org.booklore.service.metadata.parser;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.request.FetchMetadataRequest;
import org.booklore.model.dto.settings.MetadataProviderSettings;
import org.booklore.model.enums.MetadataProvider;
import org.booklore.service.appsettings.AppSettingService;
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
public class NeoDbParser implements BookParser {

    private static final String DEFAULT_BASE_URL = "https://neodb.social";
    private static final String USER_AGENT = "Grimmory/1.0";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_RESULTS = 10;
    private static final int MAX_HYDRATIONS = 5;
    private static final int MAX_TAGS = 10;
    private static final Pattern DIRECT_URL_PATTERN =
            Pattern.compile("https?://[^/\\s]+/book/([A-Za-z0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIGITS_PATTERN = Pattern.compile("(\\d+)");

    private final ObjectMapper objectMapper;
    private final AppSettingService appSettingService;
    private final HttpClient httpClient;

    @Override
    public boolean isEnabled() {
        return getSettings().map(MetadataProviderSettings.NeoDB::isEnabled).orElse(false);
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
            Matcher matcher = DIRECT_URL_PATTERN.matcher(title);
            if (matcher.find()) {
                BookMetadata direct = fetchBookByUuid(matcher.group(1));
                return direct != null ? List.of(direct) : List.of();
            }
        }

        String isbn = ParserUtils.cleanIsbn(trimToNull(request.getIsbn()));
        String author = trimToNull(request.getAuthor());

        if (isbn != null && !isbn.isBlank()) {
            List<BookMetadata> byIsbn = searchBooks(isbn);
            if (!byIsbn.isEmpty()) {
                return boostByAuthor(byIsbn, author);
            }
        }

        String query = title != null ? title : author;
        if (query == null) {
            return List.of();
        }

        List<BookMetadata> results = searchBooks(query);
        return boostByAuthor(results, author);
    }

    private List<BookMetadata> searchBooks(String query) {
        URI uri = UriComponentsBuilder.fromUriString(getBaseUrl() + "/api/catalog/search")
                .queryParam("query", query)
                .queryParam("category", "book")
                .queryParam("page", 1)
                .build()
                .encode()
                .toUri();

        String body = executeGet(uri);
        if (body == null) {
            return List.of();
        }
        return parseSearchResponse(body, true);
    }

    private BookMetadata fetchBookByUuid(String uuid) {
        if (uuid == null || uuid.isBlank()) {
            return null;
        }
        URI uri = UriComponentsBuilder.fromUriString(getBaseUrl() + "/api/book/" + uuid.trim())
                .build()
                .toUri();
        String body = executeGet(uri);
        if (body == null) {
            return null;
        }
        return parseBookDetailResponse(body);
    }

    List<BookMetadata> parseSearchResponse(String json, boolean allowHydration) {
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
            int hydrations = 0;
            for (JsonNode item : data) {
                if (results.size() >= MAX_RESULTS) {
                    break;
                }
                BookMetadata mapped = mapBookNode(item);
                if (mapped == null) {
                    continue;
                }
                if (allowHydration && hydrations < MAX_HYDRATIONS && needsHydration(mapped)) {
                    String uuid = trimToNull(item.path("uuid").asString(null));
                    if (uuid != null) {
                        hydrations++;
                        BookMetadata detailed = fetchBookByUuid(uuid);
                        if (detailed != null) {
                            mapped = detailed;
                        }
                    }
                }
                results.add(mapped);
            }
            return results;
        } catch (Exception e) {
            log.warn("Failed to parse NeoDB search response: {}", e.getMessage());
            return List.of();
        }
    }

    BookMetadata parseBookDetailResponse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            return mapBookNode(root);
        } catch (Exception e) {
            log.warn("Failed to parse NeoDB book detail response: {}", e.getMessage());
            return null;
        }
    }

    private BookMetadata mapBookNode(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }

        String title = trimToNull(node.path("title").asString(null));
        if (title == null) {
            title = trimToNull(node.path("display_title").asString(null));
        }
        if (title == null) {
            return null;
        }

        String subtitle = trimToNull(node.path("subtitle").asString(null));
        List<String> authors = extractAuthors(node);
        String publisher = extractPublisher(node);
        LocalDate publishedDate = parsePublishedDate(node);

        String rawIsbn = ParserUtils.cleanIsbn(trimToNull(node.path("isbn").asString(null)));
        String isbn13 = rawIsbn != null && rawIsbn.length() == 13 ? rawIsbn : null;
        String isbn10 = rawIsbn != null && rawIsbn.length() == 10 ? rawIsbn : null;

        Integer pageCount = parsePageCount(trimToNull(node.path("pages").asString(null)));
        String language = extractLanguage(node);
        String seriesName = trimToNull(node.path("series").asString(null));
        Set<String> categories = extractTags(node);
        String thumbnailUrl = trimToNull(node.path("cover_image_url").asString(null));
        String description = trimToNull(node.path("description").asString(null));
        if (description == null) {
            description = trimToNull(node.path("brief").asString(null));
        }
        String externalUrl = extractExternalUrl(node);
        Double rating = parseRatingOutOfFive(node.path("rating"));

        return BookMetadata.builder()
                .provider(MetadataProvider.NeoDB)
                .title(title)
                .subtitle(subtitle)
                .authors(authors)
                .publisher(publisher)
                .publishedDate(publishedDate)
                .isbn13(isbn13)
                .isbn10(isbn10)
                .pageCount(pageCount)
                .language(language)
                .seriesName(seriesName)
                .categories(categories)
                .thumbnailUrl(thumbnailUrl)
                .description(description)
                .externalUrl(externalUrl)
                .rating(rating)
                .build();
    }

    private boolean needsHydration(BookMetadata meta) {
        return (meta.getIsbn13() == null && meta.getIsbn10() == null)
                || meta.getPageCount() == null
                || meta.getPublisher() == null;
    }

    private List<String> extractAuthors(JsonNode node) {
        Set<String> authors = new LinkedHashSet<>();
        JsonNode authorArr = node.path("author");
        if (authorArr.isArray()) {
            for (JsonNode a : authorArr) {
                String name = trimToNull(a.asString(null));
                if (name != null) {
                    authors.add(name);
                }
            }
        }
        if (authors.isEmpty()) {
            JsonNode credits = node.path("credits");
            if (credits.isArray()) {
                for (JsonNode c : credits) {
                    if ("author".equalsIgnoreCase(c.path("role").asString(""))) {
                        String name = trimToNull(c.path("name").asString(null));
                        if (name != null) {
                            authors.add(name);
                        }
                    }
                }
            }
        }
        return new ArrayList<>(authors);
    }

    private String extractPublisher(JsonNode node) {
        String pubHouse = trimToNull(node.path("pub_house").asString(null));
        if (pubHouse != null) {
            return pubHouse;
        }
        JsonNode publishers = node.path("publisher");
        if (publishers.isArray() && !publishers.isEmpty()) {
            return trimToNull(publishers.get(0).asString(null));
        }
        return null;
    }

    private LocalDate parsePublishedDate(JsonNode node) {
        JsonNode yearNode = node.path("pub_year");
        if (yearNode.isInt() || yearNode.isLong()) {
            int year = yearNode.asInt();
            if (year > 0) {
                int month = node.path("pub_month").asInt(1);
                if (month < 1 || month > 12) {
                    month = 1;
                }
                return LocalDate.of(year, month, 1);
            }
        }
        String releaseDate = trimToNull(node.path("release_date").asString(null));
        if (releaseDate != null) {
            try {
                if (releaseDate.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    return LocalDate.parse(releaseDate);
                }
                if (releaseDate.matches("\\d{4}-\\d{2}")) {
                    return LocalDate.parse(releaseDate + "-01");
                }
                if (releaseDate.matches("\\d{4}")) {
                    return LocalDate.of(Integer.parseInt(releaseDate), 1, 1);
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private Integer parsePageCount(String rawPages) {
        if (rawPages == null) {
            return null;
        }
        Matcher m = DIGITS_PATTERN.matcher(rawPages);
        if (m.find()) {
            try {
                int val = Integer.parseInt(m.group(1));
                return val > 0 ? val : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private String extractLanguage(JsonNode node) {
        JsonNode lang = node.path("language");
        if (lang.isArray() && !lang.isEmpty()) {
            String code = trimToNull(lang.get(0).asString(null));
            return code != null ? code.toLowerCase(Locale.ROOT) : null;
        }
        String single = trimToNull(lang.asString(null));
        return single != null ? single.toLowerCase(Locale.ROOT) : null;
    }

    private Set<String> extractTags(JsonNode node) {
        Set<String> tags = new LinkedHashSet<>();
        JsonNode tagArr = node.path("tags");
        if (tagArr.isArray()) {
            for (JsonNode t : tagArr) {
                if (tags.size() >= MAX_TAGS) {
                    break;
                }
                String tag = trimToNull(t.asString(null));
                if (tag != null) {
                    tags.add(tag);
                }
            }
        }
        return tags;
    }

    private String extractExternalUrl(JsonNode node) {
        String id = trimToNull(node.path("id").asString(null));
        if (id != null && (id.startsWith("http://") || id.startsWith("https://"))) {
            return id;
        }
        String urlPath = trimToNull(node.path("url").asString(null));
        if (urlPath != null) {
            if (urlPath.startsWith("http://") || urlPath.startsWith("https://")) {
                return urlPath;
            }
            return getBaseUrl() + (urlPath.startsWith("/") ? urlPath : "/" + urlPath);
        }
        String uuid = trimToNull(node.path("uuid").asString(null));
        return uuid != null ? getBaseUrl() + "/book/" + uuid : null;
    }

    private Double parseRatingOutOfFive(JsonNode ratingNode) {
        if (ratingNode == null || ratingNode.isMissingNode() || ratingNode.isNull()) {
            return null;
        }
        double raw = ratingNode.asDouble(0.0);
        if (raw <= 0.0) {
            return null;
        }
        // NeoDB uses a 0-10 rating scale; normalize to Grimmory's 0-5 star scale.
        return Math.round((raw / 2.0) * 100.0) / 100.0;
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
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET();

        String token = getSettings()
                .map(MetadataProviderSettings.NeoDB::getAccessToken)
                .map(NeoDbParser::trimToNull)
                .orElse(null);
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }

        try {
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response == null) {
                return null;
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("NeoDB request {} failed with HTTP {}", uri, response.statusCode());
                return null;
            }
            return response.body();
        } catch (IOException e) {
            log.warn("Error fetching metadata from NeoDB ({}): {}", uri, e.getMessage());
        } catch (InterruptedException e) {
            log.warn("NeoDB request interrupted ({}): {}", uri, e.getMessage());
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private String getBaseUrl() {
        String configured = getSettings()
                .map(MetadataProviderSettings.NeoDB::getBaseUrl)
                .map(NeoDbParser::trimToNull)
                .orElse(null);
        if (configured == null) {
            return DEFAULT_BASE_URL;
        }
        return configured.replaceAll("/+$", "");
    }

    private Optional<MetadataProviderSettings.NeoDB> getSettings() {
        var appSettings = appSettingService.getAppSettings();
        if (appSettings == null || appSettings.getMetadataProviderSettings() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(appSettings.getMetadataProviderSettings().getNeodb());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
