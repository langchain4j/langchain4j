package dev.langchain4j.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CustomMimeTypesFileTypeDetectorTest {
    @Test
    void should_return_a_mime_type_from_default_mapping_from_path() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        Path path = Path.of("/foo/bar/index.html");
        String mimeType = detector.probeContentType(path);

        // then
        assertThat(mimeType).isEqualTo("text/html");
    }

    @Test
    void should_return_a_mime_type_from_default_mapping_from_uri() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        URI uri = URI.create("https://foo.com/bar/style.css");
        String mimeType = detector.probeContentType(uri);

        // then
        assertThat(mimeType).isEqualTo("text/css");
    }

    @Test
    void should_return_a_mime_type_for_wmv_from_default_mapping() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType("video.wmv");

        // then
        assertThat(mimeType).isEqualTo("video/wmv");
    }

    @Test
    void should_return_a_mime_type_for_m4a_from_default_mapping() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType("audio.m4a");

        // then
        assertThat(mimeType).isEqualTo("audio/m4a");
    }

    @Test
    void should_return_a_mime_type_from_default_mapping_from_string() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType("README.md");

        // then
        assertThat(mimeType).isEqualTo("text/x-markdown");
    }

    @Test
    void can_provide_custom_mapping() {
        // given
        Map<String, String> mapping = new HashMap<>();
        mapping.put("abcd", "text/abcd");
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector(mapping);

        // when
        String mimeType = detector.probeContentType("foo.abcd");

        // then
        assertThat(mimeType).isEqualTo("text/abcd");
    }

    @Test
    void should_return_null_when_no_mapping_exist_from_path() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType("foo.banana");

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_return_null_when_no_mapping_exist_from_uri() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create("https://foo.bar.com/baz.yui"));

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_return_mime_type_from_website_from_uri() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create("https://docs.langchain4j.dev/logo.svg"));

        // then
        assertThat(mimeType).isEqualTo("image/svg+xml");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://example.org/cat",
                "http://example.org/cat.banana",
                "http://example.org/some.path/cat",
                "http://example.org/cat?query=dog.png"
            })
    void should_fail_to_detect_mime_type(String url) throws MalformedURLException, URISyntaxException {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(new URL(url).toURI());

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_handle_null_path_input() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when/then
        assertThatThrownBy(() -> detector.probeContentType((Path) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void should_handle_null_uri_input() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when/then
        assertThatThrownBy(() -> detector.probeContentType((URI) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void should_handle_null_string_input() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when/then
        assertThatThrownBy(() -> detector.probeContentType((String) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void should_handle_empty_string_input() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType("");

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_handle_file_without_extension() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType("README");

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_be_case_insensitive_for_extensions() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String lowerCaseMimeType = detector.probeContentType("document.pdf");
        String upperCaseMimeType = detector.probeContentType("document.PDF");
        String mixedCaseMimeType = detector.probeContentType("document.PdF");

        // then
        assertThat(lowerCaseMimeType).isEqualTo("application/pdf");
        assertThat(upperCaseMimeType).isEqualTo("application/pdf");
        assertThat(mixedCaseMimeType).isEqualTo("application/pdf");
    }

    @Test
    void should_handle_path_with_no_filename() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(Path.of("/foo/bar/"));

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_handle_relative_paths() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(Path.of("./docs/readme.txt"));

        // then
        assertThat(mimeType).isEqualTo("text/plain");
    }

    @Test
    void should_handle_complex_uri_with_query_parameters() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(
                URI.create("https://example.com/api/download/image.jpg?version=1&format=high"));

        // then
        assertThat(mimeType).isEqualTo("image/jpeg");
    }

    @Test
    void should_handle_uri_with_fragment() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create("https://example.com/docs/guide.html#section1"));

        // then
        assertThat(mimeType).isEqualTo("text/html");
    }

    @Test
    void should_override_default_mapping_with_custom() {
        // given
        Map<String, String> customMapping = new HashMap<>();
        customMapping.put("html", "application/custom-html");
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector(customMapping);

        // when
        String mimeType = detector.probeContentType("index.html");

        // then
        assertThat(mimeType).isEqualTo("application/custom-html");
    }

    @Test
    void should_fallback_to_default_when_custom_mapping_missing() {
        // given
        Map<String, String> customMapping = new HashMap<>();
        customMapping.put("custom", "application/custom");
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector(customMapping);

        // when
        String mimeType = detector.probeContentType("style.css");

        // then
        assertThat(mimeType).isEqualTo("text/css");
    }

    @Test
    void should_handle_empty_custom_mapping() {
        // given
        Map<String, String> emptyMapping = new HashMap<>();
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector(emptyMapping);

        // when
        String mimeType = detector.probeContentType("document.pdf");

        // then
        assertThat(mimeType).isEqualTo("application/pdf");
    }

    @Test
    void should_handle_null_custom_mapping() {
        // given/when/then
        assertThatThrownBy(() -> new CustomMimeTypesFileTypeDetector(null)).isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "document.pdf", "spreadsheet.xlsx", "presentation.pptx",
                "document.docx", "archive.zip", "compressed.rar",
                "data.json", "config.xml"
            })
    void should_detect_common_application_formats(String filename) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(filename);

        // then
        assertThat(mimeType).startsWith("application/");
    }

    @Test
    void should_handle_file_with_leading_dot() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(".hidden.txt");

        // then
        assertThat(mimeType).isEqualTo("text/plain");
    }

    @Test
    void should_handle_file_with_only_extension() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(".css");

        // then
        assertThat(mimeType).isEqualTo("text/css");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://example.com/", // path is "/", which has no file name
                "https://example.com", // no path at all
                "gs://my-bucket" // no path at all
            })
    void should_return_null_for_uri_without_file_name(String url) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create(url));

        // then
        assertThat(mimeType).isNull();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "data:image/png;base64,iVBORw0KGgo=", // opaque URI: getPath() is null
                "mailto:someone@example.com",
                "urn:isbn:0451450523"
            })
    void should_return_null_for_opaque_uri(String url) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create(url));

        // then
        assertThat(mimeType).isNull();
    }

    @Test
    void should_still_detect_mime_type_for_uri_with_file_name() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create("gs://my-bucket/audio.mp3"));

        // then
        assertThat(mimeType).isEqualTo("audio/mp3");
    }

    @Test
    void should_guess_mime_type_of_remote_uri_from_file_name_only(@TempDir Path directory) throws Exception {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();
        Path file = directory.resolve("picture");
        byte[] pngHeader = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R'};
        Files.write(file, pngHeader);
        URI remoteUri = new URI("https", "example.com", file.toUri().getPath(), null);

        // when-then
        assertThat(detector.probeContentType(file.toUri())).isEqualTo("image/png");
        assertThat(detector.probeContentType(remoteUri)).isNull();
        assertThat(detector.probeContentType(URI.create("https://example.com/images/picture.png")))
                .isEqualTo("image/png");
    }

    @ParameterizedTest
    @CsvSource({
        "https://example.com/photos/IMG_1234.heic, image/heic",
        "https://example.com/photos/IMG_1234.HEIF, image/heif",
        "https://example.com/clips/clip.3gp, video/3gpp",
        "https://example.com/images/a%00.png, image/png",
        "https://commons.wikimedia.org/wiki/Special:FilePath/Example.jpg, image/jpeg",
        "https://example.com/2026-11-17T10:00:00.jpg, image/jpeg",
        "gs://my-bucket/clips/clip.mp4, video/mp4"
    })
    void should_guess_mime_type_of_remote_uri_from_its_name(String uri, String expectedMimeType) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when-then
        assertThat(detector.probeContentType(URI.create(uri))).isEqualTo(expectedMimeType);
        assertThat(detector.probeContentTypeFromName(URI.create(uri))).isEqualTo(expectedMimeType);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://example.com/",
                "https://example.com",
                "https://example.com/images/",
                "data:image/png;base64,iVBORw0KGgo=",
                "https://example.com/images/picture"
            })
    void should_return_null_from_name_when_uri_has_no_known_file_name(String url) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when-then
        assertThat(detector.probeContentTypeFromName(URI.create(url))).isNull();
    }

    @Test
    void should_guess_mime_type_from_name_only_also_for_local_file(@TempDir Path directory) throws Exception {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();
        Path file = directory.resolve("picture");
        byte[] pngHeader = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R'};
        Files.write(file, pngHeader);

        // when-then
        assertThat(detector.probeContentTypeFromName(file.toUri())).isNull();
        assertThat(detector.probeContentTypeFromName(URI.create(file.toUri().getPath())))
                .isNull();
        assertThat(detector.probeContentTypeFromName(
                        directory.resolve("picture.png").toUri()))
                .isEqualTo("image/png");
    }

    @Test
    void should_return_empty_extension_for_path_without_file_name() {
        // when/then
        assertThat(CustomMimeTypesFileTypeDetector.extension(Path.of("/"))).isEmpty();
    }

    @Test
    void should_not_throw_for_path_without_file_name() {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when/then
        assertThatCode(() -> detector.probeContentType(Path.of("/"))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
        "file:///C:/dir/picture.png, image/png",
        "file:/C:/dir/picture.png, image/png",
        "file:///C:/dir/picture.png?v=1, image/png",
        "file:///C:/dir/picture.png#section, image/png",
        "file://localhost/C:/dir/picture.png, image/png",
        "file://localhost/tmp/picture.png, image/png",
        "file:///tmp/picture.png?v=1#section, image/png",
        "file:///tmp/my%20picture.png, image/png",
        "file:///C:/dir/my%20picture.png?v=1, image/png",
        "FILE:///C:/dir/picture.png?v=1, image/png",
        "/tmp/picture.png, image/png",
        "/tmp/picture.png?v=1, image/png",
        "docs/readme.txt, text/plain"
    })
    void should_detect_mime_type_for_file_and_schemeless_uris(String url, String expectedMimeType) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create(url));

        // then
        assertThat(mimeType).isEqualTo(expectedMimeType);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "file:///",
                "file://localhost/",
                "file:///C:/",
                "file:///C:/dir/picture",
                "file:///C:/dir/picture.banana?v=1",
                "file:notes.txt"
            })
    void should_return_null_for_file_uri_without_detectable_mime_type(String url) {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();

        // when
        String mimeType = detector.probeContentType(URI.create(url));

        // then
        assertThat(mimeType).isNull();
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "NULL",
            value = {
                "NULL, NULL, NULL",
                "NULL, v=1, NULL",
                "NULL, NULL, foo",
                "localhost, NULL, NULL",
                "localhost, v=1, foo"
            })
    void should_sniff_local_file_content_for_file_uri_variants(
            String authority, String query, String fragment, @TempDir Path directory) throws Exception {
        // given
        CustomMimeTypesFileTypeDetector detector = new CustomMimeTypesFileTypeDetector();
        Path file = directory.resolve("my picture");
        byte[] pngHeader = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R'};
        Files.write(file, pngHeader);
        URI base = file.toUri();
        URI uri = new URI(base.getScheme(), authority, base.getPath(), query, fragment);

        // when
        String mimeType = detector.probeContentType(uri);

        // then
        assertThat(mimeType).isEqualTo("image/png");
    }
}
