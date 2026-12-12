package dev.langchain4j.internal;

import static com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY;
import static com.fasterxml.jackson.annotation.PropertyAccessor.FIELD;
import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS;
import static com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT;
import static java.time.format.DateTimeFormatter.ISO_INSTANT;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_DATE;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_TIME;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_ZONED_DATE_TIME;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.MapperConfig;
import com.fasterxml.jackson.databind.introspect.AnnotatedClass;
import com.fasterxml.jackson.databind.introspect.AnnotationIntrospectorPair;
import com.fasterxml.jackson.databind.introspect.NopAnnotationIntrospector;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.jsontype.NamedType;
import com.fasterxml.jackson.databind.jsontype.TypeResolverBuilder;
import com.fasterxml.jackson.databind.jsontype.impl.StdTypeResolverBuilder;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import dev.langchain4j.Internal;
import java.io.IOException;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

/**
 * A JSON codec implementation using Jackson for serialization and deserialization.
 * Provides methods to convert objects to their JSON representation and parse JSON strings into objects.
 * Customizes the behavior of the Jackson {@link ObjectMapper} to support serialization and deserialization
 * of {@code java.time} types such as {@link LocalDate}, {@link LocalTime}, {@link LocalDateTime},
 * {@link Instant}, {@link OffsetDateTime}, {@link ZonedDateTime}, {@link Duration}, and {@link Period}.
 */
@Internal
class JacksonJsonCodec implements Json.JsonCodec {

    private final ObjectMapper objectMapper;

    private static ObjectMapper createObjectMapper() {

        SimpleModule module = new SimpleModule("langchain4j-module");

        module.addSerializer(LocalDate.class, new StdSerializer<>(LocalDate.class) {
            @Override
            public void serialize(LocalDate value, JsonGenerator gen, SerializerProvider provider) throws IOException {
                gen.writeString(value.format(ISO_LOCAL_DATE));
            }
        });

        module.addDeserializer(LocalDate.class, new JsonDeserializer<>() {
            @Override
            public LocalDate deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isObject()) {
                    int year = node.get("year").asInt();
                    int month = node.get("month").asInt();
                    int day = node.get("day").asInt();
                    return LocalDate.of(year, month, day);
                } else {
                    return LocalDate.parse(node.asText(), ISO_LOCAL_DATE);
                }
            }
        });

        module.addSerializer(LocalTime.class, new StdSerializer<>(LocalTime.class) {
            @Override
            public void serialize(LocalTime value, JsonGenerator gen, SerializerProvider provider) throws IOException {
                gen.writeString(value.format(ISO_LOCAL_TIME));
            }
        });

        module.addDeserializer(LocalTime.class, new JsonDeserializer<>() {
            @Override
            public LocalTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isObject()) {
                    int hour = node.get("hour").asInt();
                    int minute = node.get("minute").asInt();
                    int second = Optional.ofNullable(node.get("second"))
                            .map(JsonNode::asInt)
                            .orElse(0);
                    int nano = Optional.ofNullable(node.get("nano"))
                            .map(JsonNode::asInt)
                            .orElse(0);
                    return LocalTime.of(hour, minute, second, nano);
                } else {
                    return LocalTime.parse(node.asText(), ISO_LOCAL_TIME);
                }
            }
        });

        module.addSerializer(LocalDateTime.class, new StdSerializer<>(LocalDateTime.class) {
            @Override
            public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider provider)
                    throws IOException {
                gen.writeString(value.format(ISO_LOCAL_DATE_TIME));
            }
        });

        module.addDeserializer(LocalDateTime.class, new JsonDeserializer<>() {
            @Override
            public LocalDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isObject()) {
                    JsonNode date = node.get("date");
                    int year = date.get("year").asInt();
                    int month = date.get("month").asInt();
                    int day = date.get("day").asInt();
                    JsonNode time = node.get("time");
                    int hour = time.get("hour").asInt();
                    int minute = time.get("minute").asInt();
                    int second = Optional.ofNullable(time.get("second"))
                            .map(JsonNode::asInt)
                            .orElse(0);
                    int nano = Optional.ofNullable(time.get("nano"))
                            .map(JsonNode::asInt)
                            .orElse(0);
                    return LocalDateTime.of(year, month, day, hour, minute, second, nano);
                } else {
                    return LocalDateTime.parse(node.asText(), ISO_LOCAL_DATE_TIME);
                }
            }
        });

        module.addSerializer(Instant.class, new StdSerializer<>(Instant.class) {
            @Override
            public void serialize(Instant value, JsonGenerator gen, SerializerProvider provider) throws IOException {
                gen.writeString(ISO_INSTANT.format(value));
            }
        });

        module.addDeserializer(Instant.class, new JsonDeserializer<>() {
            @Override
            public Instant deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isNumber()) {
                    return instantFromNumber(node);
                }
                return Instant.parse(node.asText());
            }
        });

        module.addSerializer(OffsetDateTime.class, new StdSerializer<>(OffsetDateTime.class) {
            @Override
            public void serialize(OffsetDateTime value, JsonGenerator gen, SerializerProvider provider)
                    throws IOException {
                gen.writeString(value.format(ISO_OFFSET_DATE_TIME));
            }
        });

        module.addDeserializer(OffsetDateTime.class, new JsonDeserializer<>() {
            @Override
            public OffsetDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isNumber()) {
                    return OffsetDateTime.ofInstant(instantFromNumber(node), ZoneOffset.UTC);
                }
                return OffsetDateTime.parse(node.asText(), ISO_OFFSET_DATE_TIME);
            }
        });

        module.addSerializer(ZonedDateTime.class, new StdSerializer<>(ZonedDateTime.class) {
            @Override
            public void serialize(ZonedDateTime value, JsonGenerator gen, SerializerProvider provider)
                    throws IOException {
                gen.writeString(value.format(ISO_OFFSET_DATE_TIME));
            }
        });

        module.addDeserializer(ZonedDateTime.class, new JsonDeserializer<>() {
            @Override
            public ZonedDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isNumber()) {
                    return ZonedDateTime.ofInstant(instantFromNumber(node), ZoneOffset.UTC);
                }
                return ZonedDateTime.parse(node.asText(), ISO_ZONED_DATE_TIME);
            }
        });

        module.addSerializer(Duration.class, new StdSerializer<>(Duration.class) {
            @Override
            public void serialize(Duration value, JsonGenerator gen, SerializerProvider provider) throws IOException {
                gen.writeString(value.toString());
            }
        });

        module.addDeserializer(Duration.class, new JsonDeserializer<>() {
            @Override
            public Duration deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                if (node.isNumber()) {
                    Instant instant = instantFromNumber(node);
                    return Duration.ofSeconds(instant.getEpochSecond(), instant.getNano());
                }
                return Duration.parse(node.asText());
            }
        });

        module.addSerializer(Period.class, new StdSerializer<>(Period.class) {
            @Override
            public void serialize(Period value, JsonGenerator gen, SerializerProvider provider) throws IOException {
                gen.writeString(value.toString());
            }
        });

        module.addDeserializer(Period.class, new JsonDeserializer<>() {
            @Override
            public Period deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.getCodec().readTree(p);
                return Period.parse(node.asText());
            }
        });

        ObjectMapper mapper = JsonMapper.builder()
                .visibility(FIELD, ANY)
                .disable(INDENT_OUTPUT) // disabled on purpose to save tokens when sending tool results to LLM
                .enable(FAIL_ON_UNKNOWN_PROPERTIES) // enabled on purpose to prevent issues caused by LLM hallucinations
                .enable(ACCEPT_CASE_INSENSITIVE_ENUMS)
                .build()
                .findAndRegisterModules()
                .registerModule(module);

        // Make sealed interfaces/classes deserializable as polymorphic types without the user
        // having to add @JsonTypeInfo+@JsonSubTypes. We synthesize equivalent metadata via a
        // custom AnnotationIntrospector consulted ahead of Jackson's default one.
        mapper.setAnnotationIntrospector(AnnotationIntrospectorPair.pair(
                new SealedTypePolymorphicIntrospector(),
                mapper.getDeserializationConfig().getAnnotationIntrospector()));
        return mapper;
    }

    private static Instant instantFromNumber(JsonNode node) {
        BigDecimal seconds = node.decimalValue();
        long wholeSeconds = seconds.longValue();
        int nanos = seconds.subtract(BigDecimal.valueOf(wholeSeconds))
                .movePointRight(9)
                .intValue();
        return Instant.ofEpochSecond(wholeSeconds, nanos);
    }

    /**
     * Constructs a JacksonJsonCodec instance with the provided ObjectMapper.
     *
     * @param objectMapper the ObjectMapper to use for JSON serialization and deserialization.
     */
    public JacksonJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Constructs a JacksonJsonCodec instance with a default ObjectMapper.
     * The default ObjectMapper is configured with custom serializers and deserializers
     * for {@code java.time} types such as LocalDate, LocalTime, LocalDateTime, Instant,
     * OffsetDateTime, ZonedDateTime, Duration, and Period.
     * It also registers other modules found on the classpath
     * and throws exceptions for unknown properties to improve handling of unexpected input.
     */
    public JacksonJsonCodec() {
        this(createObjectMapper());
    }

    @Override
    public String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public <T> T fromJson(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public <T> T fromJson(String json, Type type) {
        try {
            return objectMapper.readValue(json, objectMapper.constructType(type));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Returns the ObjectMapper instance used for JSON processing.
     *
     * @return the ObjectMapper instance.
     */
    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    /**
     * Synthesizes {@code @JsonTypeInfo} + {@code @JsonSubTypes} metadata for sealed types that
     * carry no Jackson polymorphism annotations of their own. With this introspector consulted
     * ahead of Jackson's default one, sealed bases dispatch natively via the same discriminator
     * langchain4j puts in the schema — no custom deserializer needed.
     */
    private static final class SealedTypePolymorphicIntrospector extends NopAnnotationIntrospector {

        @Override
        public TypeResolverBuilder<?> findTypeResolver(
                MapperConfig<?> config, AnnotatedClass ac, com.fasterxml.jackson.databind.JavaType baseType) {
            Class<?> raw = ac.getRawType();
            if (!shouldHandle(raw)) {
                return null;
            }
            StdTypeResolverBuilder builder = new StdTypeResolverBuilder()
                    .init(JsonTypeInfo.Id.NAME, null)
                    .inclusion(JsonTypeInfo.As.PROPERTY)
                    .typeProperty(PolymorphicTypes.discriminatorPropertyName(raw))
                    .typeIdVisibility(false);
            return builder;
        }

        @Override
        public List<NamedType> findSubtypes(com.fasterxml.jackson.databind.introspect.Annotated a) {
            Class<?> raw = a.getRawType();
            if (!shouldHandle(raw)) {
                return null;
            }
            return PolymorphicTypes.findConcreteSubtypes(raw).stream()
                    .map(sub -> new NamedType(sub, PolymorphicTypes.discriminatorValue(raw, sub)))
                    .toList();
        }

        private static boolean shouldHandle(Class<?> raw) {
            // Step in for any polymorphic base that doesn't already declare its own type-info
            // strategy via @JsonTypeInfo. This covers both sealed types (no annotations) and
            // types that only use @JsonSubTypes for subtype enumeration.
            return raw.getAnnotation(JsonTypeInfo.class) == null && PolymorphicTypes.isPolymorphic(raw);
        }
    }
}
