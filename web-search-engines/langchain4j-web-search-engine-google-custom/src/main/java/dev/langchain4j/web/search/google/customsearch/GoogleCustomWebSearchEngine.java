package dev.langchain4j.web.search.google.customsearch;

import static com.google.api.services.customsearch.v1.model.Search.Queries;
import static dev.langchain4j.internal.UriUtils.createUriSafely;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.stream.Collectors.toList;

import com.google.api.client.json.GenericJson;
import com.google.api.services.customsearch.v1.model.Result;
import com.google.api.services.customsearch.v1.model.Search;
import dev.langchain4j.web.search.WebSearchEngine;
import dev.langchain4j.web.search.WebSearchInformationResult;
import dev.langchain4j.web.search.WebSearchOrganicResult;
import dev.langchain4j.web.search.WebSearchRequest;
import dev.langchain4j.web.search.WebSearchResults;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * An implementation of a {@link WebSearchEngine} that uses
 * <a href="https://programmablesearchengine.google.com/">Google Custom Search API</a> for performing web searches.
 *
 * @deprecated Google discontinues the Custom Search JSON API on January 1, 2027
 * (see the <a href="https://developers.google.com/custom-search/v1/overview">announcement</a>).
 * After that date, this class will no longer work. It will be removed in a future release.
 * Use another {@link WebSearchEngine} instead, for example {@code TavilyWebSearchEngine}
 * from the {@code langchain4j-web-search-engine-tavily} module or {@code SearchApiWebSearchEngine}
 * from the {@code langchain4j-web-search-engine-searchapi} module.
 */
@Deprecated(since = "1.26.0-beta36", forRemoval = true)
public class GoogleCustomWebSearchEngine implements WebSearchEngine {

    private final GoogleCustomSearchApiClient googleCustomSearchApiClient;
    private final Boolean includeImages;

    /**
     * Constructs a new GoogleCustomWebSearchEngine with the specified parameters.
     *
     * @param apiKey        the Google Search API key for accessing the Google Custom Search API
     *                      <p>
     *                      You can just generate an API key <a href="https://developers.google.com/custom-search/docs/paid_element#api_key">here</a>
     * @param csi           the Custom Search ID parameter for search the entire web
     *                      <p>
     *                      You can create a Custom Search Engine <a href="https://cse.google.com/cse/create/new">here</a>
     * @param siteRestrict  if your Search Engine is restricted to only searching specific sites, you can set this parameter to true.
     *                      <p>
     *                      Default value is false. View the documentation for more information <a href="https://developers.google.com/custom-search/v1/site_restricted_api">here</a>
     * @param includeImages If it is true then include public images relevant to the query. This can add more latency to the search.
     *                      <p>
     *                      Default value is false.
     * @param timeout       the timeout duration for API requests
     *                      <p>
     *                      Default value is 60 seconds.
     * @param maxRetries    the maximum number of retries for API requests
     *                      <p>
     *                      Default value is 2.
     * @param logRequests   whether to log API requests
     *                      <p>
     *                      Default value is false.
     * @param logResponses  whether to log API responses
     *                      <p>
     *                      Default value is false.
     */
    public GoogleCustomWebSearchEngine(
            String apiKey,
            String csi,
            Boolean siteRestrict,
            Boolean includeImages,
            Duration timeout,
            Integer maxRetries,
            Boolean logRequests,
            Boolean logResponses) {

        this.googleCustomSearchApiClient = GoogleCustomSearchApiClient.builder()
                .apiKey(apiKey)
                .csi(csi)
                .siteRestrict(getOrDefault(siteRestrict, false))
                .timeout(getOrDefault(timeout, Duration.ofSeconds(60)))
                .maxRetries(getOrDefault(maxRetries, 2))
                .logRequests(getOrDefault(logRequests, false))
                .logResponses(getOrDefault(logResponses, false))
                .build();
        this.includeImages = getOrDefault(includeImages, false);
    }

    /**
     * Creates a new builder for constructing a GoogleCustomWebSearchEngine with the specified API key and Custom Search ID.
     *
     * @param apiKey the API key for accessing the Google Custom Search API
     * @param csi    the Custom Search ID parameter for search the entire web
     * @return a new builder instance
     */
    public static GoogleCustomWebSearchEngine withApiKeyAndCsi(String apiKey, String csi) {
        return GoogleCustomWebSearchEngine.builder().apiKey(apiKey).csi(csi).build();
    }

    public static GoogleCustomWebSearchEngineBuilder builder() {
        return new GoogleCustomWebSearchEngineBuilder();
    }

    @Override
    public WebSearchResults search(WebSearchRequest webSearchRequest) {
        ensureNotNull(webSearchRequest, "webSearchRequest");

        Queries.Request requestQuery = new Queries.Request();
        requestQuery.setSearchTerms(webSearchRequest.searchTerms());
        requestQuery.setCount(getOrDefault(webSearchRequest.maxResults(), 5));
        requestQuery.setGl(webSearchRequest.geoLocation());
        requestQuery.setLanguage(webSearchRequest.language());
        requestQuery.setStartPage(webSearchRequest.startPage());
        requestQuery.setStartIndex(webSearchRequest.startIndex());
        requestQuery.setSafe(webSearchRequest.safeSearch() ? "active" : "off");
        requestQuery.setFilter("1"); // By default, applies filtering to remove duplicate content
        requestQuery.setCr(setCountryRestrict(webSearchRequest));
        webSearchRequest.additionalParams().forEach(requestQuery::set);

        boolean searchTypeImage = "image".equals(requestQuery.getSearchType());

        // Web search
        Search search = googleCustomSearchApiClient.searchResults(requestQuery);
        Map<String, Object> searchMetadata = toSearchMetadata(search, searchTypeImage);
        Map<String, Object> searchInformationMetadata = new HashMap<>();

        // Images search
        if (Boolean.TRUE.equals(includeImages) && !searchTypeImage) {
            requestQuery.setSearchType("image");
            Search imagesSearch = googleCustomSearchApiClient.searchResults(requestQuery);
            addImagesToSearchInformation(searchInformationMetadata, toImageSearchResults(imagesSearch));
        }

        return WebSearchResults.from(
                searchMetadata,
                WebSearchInformationResult.from(
                        Long.valueOf(getOrDefault(search.getSearchInformation().getTotalResults(), "0")),
                        !isNullOrEmpty(search.getQueries().getRequest())
                                ? calculatePageNumberFromQueries(
                                        search.getQueries().getRequest().get(0))
                                : 1,
                        searchInformationMetadata.isEmpty() ? null : searchInformationMetadata),
                toWebSearchOrganicResults(search, searchTypeImage));
    }

    private static void addImagesToSearchInformation(
            Map<String, Object> searchInformationMetadata, List<ImageSearchResult> images) {
        if (!isNullOrEmpty(images)) {
            searchInformationMetadata.put("images", images);
        }
    }

    static List<ImageSearchResult> toImageSearchResults(Search imagesSearch) {
        if (isNullOrEmpty(imagesSearch.getItems())) {
            return new ArrayList<>();
        }
        return imagesSearch.getItems().stream()
                .map(result -> {
                    // Skip results whose primary image link cannot be resolved into a URI,
                    // so a single unresolvable link does not abort the whole search.
                    URI imageLink = createUriSafely(result.getLink());
                    if (imageLink == null) {
                        return null;
                    }
                    return ImageSearchResult.from(
                            result.getTitle(),
                            imageLink,
                            createUriSafely(result.getImage().getContextLink()),
                            createUriSafely(result.getImage().getThumbnailLink()));
                })
                .filter(Objects::nonNull)
                .collect(toList());
    }

    private static Map<String, Object> toSearchMetadata(Search search, boolean searchTypeImage) {
        if (search == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> searchMetadata = new HashMap<>();
        searchMetadata.put("status", "Success");
        searchMetadata.put("searchTime", search.getSearchInformation().getSearchTime());
        searchMetadata.put("processedAt", LocalDateTime.now().toString());
        searchMetadata.put("searchType", searchTypeImage ? "images" : "web");
        searchMetadata.putAll(search.getContext());
        return searchMetadata;
    }

    private static Map<String, String> toResultMetadataMap(Result result, boolean searchTypeImage) {
        Map<String, String> metadata = new HashMap<>();
        // Image search type
        if (searchTypeImage) {
            metadata.put("imageLink", result.getLink());
            metadata.put("contextLink", result.getImage().getContextLink());
            metadata.put("thumbnailLink", result.getImage().getThumbnailLink());
            metadata.put("mimeType", result.getMime());
            return metadata;
        }
        // Web search type
        if (!isNullOrEmpty(result.getPagemap())) {
            result.getPagemap().forEach((key, value) -> {
                if (key.equals("metatags")) {
                    if (value instanceof List) {
                        metadata.put(
                                key,
                                ((List<?>) value)
                                        .stream()
                                                .map(Object::toString)
                                                .reduce((a, b) -> a + ", " + b)
                                                .orElse(""));
                    } else {
                        metadata.put(key, value.toString());
                    }
                }
                metadata.put("mimeType", isNotNullOrBlank(result.getMime()) ? result.getMime() : "text/html");
            });
            return metadata;
        }
        return Collections.emptyMap();
    }

    static List<WebSearchOrganicResult> toWebSearchOrganicResults(Search search, Boolean searchTypeImage) {
        if (isNullOrEmpty(search.getItems())) {
            return new ArrayList<>();
        }
        return search.getItems().stream()
                .map(result -> {
                    // Skip results whose link cannot be resolved into a URI,
                    // so a single unresolvable link does not abort the whole search.
                    URI url = createUriSafely(result.getLink());
                    if (url == null) {
                        return null;
                    }
                    return WebSearchOrganicResult.from(
                            result.getTitle(),
                            url,
                            result.getSnippet(),
                            null, // by default google custom search api does not return content
                            toResultMetadataMap(result, searchTypeImage));
                })
                .filter(Objects::nonNull)
                .collect(toList());
    }

    private static Integer calculatePageNumberFromQueries(GenericJson query) {
        if (query instanceof Queries.PreviousPage previousPage) {
            return calculatePageNumber(previousPage.getStartIndex(), previousPage.getCount());
        }
        if (query instanceof Queries.Request currentPage) {
            return calculatePageNumber(getOrDefault(currentPage.getStartIndex(), 1), currentPage.getCount());
        }
        if (query instanceof Queries.NextPage nextPage) {
            return calculatePageNumber(nextPage.getStartIndex(), nextPage.getCount());
        }
        return null;
    }

    private static Integer calculatePageNumber(Integer startIndex, Integer count) {
        if (startIndex == null) return null;
        int pageSize = Math.min(Math.max(getOrDefault(count, 10), 1), 10);
        return ((startIndex - 1) / pageSize) + 1;
    }

    static String setCountryRestrict(WebSearchRequest webSearchRequest) {
        return webSearchRequest.additionalParams().get("cr") != null
                ? webSearchRequest.additionalParams().get("cr").toString()
                : isNotNullOrBlank(webSearchRequest.geoLocation())
                        ? "country" + webSearchRequest.geoLocation().toUpperCase(Locale.ROOT)
                        : ""; // default value
    }

    public static final class ImageSearchResult {
        private final String title;
        private final URI imageLink;
        private final URI contextLink;
        private final URI thumbnailLink;

        private ImageSearchResult(String title, URI imageLink) {
            this.title = ensureNotNull(title, "title");
            this.imageLink = ensureNotNull(imageLink, "imageLink");
            this.contextLink = null;
            this.thumbnailLink = null;
        }

        private ImageSearchResult(String title, URI imageLink, URI contextLink, URI thumbnailLink) {
            this.title = ensureNotNull(title, "title");
            this.imageLink = ensureNotNull(imageLink, "imageLink");
            this.contextLink = contextLink;
            this.thumbnailLink = thumbnailLink;
        }

        public String title() {
            return title;
        }

        public URI imageLink() {
            return imageLink;
        }

        public URI contextLink() {
            return contextLink;
        }

        public URI thumbnailLink() {
            return thumbnailLink;
        }

        @Override
        public String toString() {
            return "ImageSearchResult{" + "title='"
                    + title + '\'' + ", imageLink="
                    + imageLink + ", contextLink="
                    + contextLink + ", thumbnailLink="
                    + thumbnailLink + '}';
        }

        public static ImageSearchResult from(String title, URI imageLink) {
            return new ImageSearchResult(title, imageLink);
        }

        public static ImageSearchResult from(String title, URI imageLink, URI contextLink, URI thumbnailLink) {
            return new ImageSearchResult(title, imageLink, contextLink, thumbnailLink);
        }
    }

    public static class GoogleCustomWebSearchEngineBuilder {
        private String apiKey;
        private String csi;
        private Boolean siteRestrict;
        private Boolean includeImages;
        private Duration timeout;
        private Integer maxRetries;
        private Boolean logRequests;
        private Boolean logResponses;

        GoogleCustomWebSearchEngineBuilder() {}

        public GoogleCustomWebSearchEngineBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder csi(String csi) {
            this.csi = csi;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder siteRestrict(Boolean siteRestrict) {
            this.siteRestrict = siteRestrict;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder includeImages(Boolean includeImages) {
            this.includeImages = includeImages;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder maxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder logRequests(Boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public GoogleCustomWebSearchEngineBuilder logResponses(Boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public GoogleCustomWebSearchEngine build() {
            return new GoogleCustomWebSearchEngine(
                    this.apiKey,
                    this.csi,
                    this.siteRestrict,
                    this.includeImages,
                    this.timeout,
                    this.maxRetries,
                    this.logRequests,
                    this.logResponses);
        }

        public String toString() {
            return "GoogleCustomWebSearchEngine.GoogleCustomWebSearchEngineBuilder(apiKey="
                    + (this.apiKey == null ? null : "********") + ", csi="
                    + this.csi + ", siteRestrict=" + this.siteRestrict + ", includeImages=" + this.includeImages
                    + ", timeout=" + this.timeout + ", maxRetries=" + this.maxRetries + ", logRequests="
                    + this.logRequests + ", logResponses=" + this.logResponses + ")";
        }
    }
}
