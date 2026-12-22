package dev.langchain4j.jackson3;

import static com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY;
import static com.fasterxml.jackson.annotation.PropertyAccessor.CREATOR;
import static com.fasterxml.jackson.annotation.PropertyAccessor.FIELD;
import static tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS;

import dev.langchain4j.Internal;
import dev.langchain4j.exception.JsonReadException;
import dev.langchain4j.exception.JsonWriteException;
import dev.langchain4j.internal.Json;
import java.lang.reflect.Type;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.introspect.AnnotationIntrospectorPair;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.json.JsonMapper;

/**
 * Jackson 3 implementation of {@link Json.JsonCodec}.
 *
 * <p>Configuration mirrors the Jackson 2 default codec, including the 2.x defaults that
 * Jackson 3 changed. Those are pinned explicitly so that swapping the codec does not also
 * change behaviour.
 */
@Internal
public class Jackson3JsonCodec implements Json.JsonCodec {

    private final ObjectMapper objectMapper;
    private final ObjectMapper objectMapperWithBigDecimalsForFloats;

    static ObjectMapper createObjectMapper() {
        return Jackson3Defaults.pinJackson2Defaults(JsonMapper.builder())
                .changeDefaultVisibility(vc -> vc.withVisibility(FIELD, ANY).withVisibility(CREATOR, ANY))
                // same intent as the Jackson 2 codec
                .disable(SerializationFeature.INDENT_OUTPUT)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
                // together with CREATOR visibility above: the Jackson 2 codec gets the same from
                // jackson-module-parameter-names, which findAndRegisterModules() picks up in Spring
                // Boot and Quarkus applications
                .enable(MapperFeature.DETECT_PARAMETER_NAMES)
                // the Jackson 2 codec calls findAndRegisterModules(); without the same here, a
                // user's own datatype module - Kotlin, Guava, Joda - would be picked up on the
                // default codec and silently dropped on this one
                .findAndAddModules()
                .addModule(Jackson3LangChain4jModule.create())
                .annotationIntrospector(new AnnotationIntrospectorPair(
                        new Jackson3SealedTypeIntrospector(), new JacksonAnnotationIntrospector()))
                .build();
    }

    public Jackson3JsonCodec() {
        this(createObjectMapper());
    }

    public Jackson3JsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.objectMapperWithBigDecimalsForFloats =
                objectMapper.rebuild().enable(USE_BIG_DECIMAL_FOR_FLOATS).build();
    }

    @Override
    public String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JacksonException e) {
            throw new JsonWriteException(e);
        }
    }

    @Override
    public <T> T fromJson(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JacksonException e) {
            throw new JsonReadException(e);
        }
    }

    @Override
    public <T> T fromJson(String json, Type type) {
        try {
            return objectMapper.readValue(json, objectMapper.constructType(type));
        } catch (JacksonException e) {
            throw new JsonReadException(e);
        }
    }

    @Override
    public <T> T fromJsonWithBigDecimalsForFloats(String json, Type type) {
        try {
            return objectMapperWithBigDecimalsForFloats.readValue(
                    json, objectMapperWithBigDecimalsForFloats.constructType(type));
        } catch (JacksonException e) {
            throw new JsonReadException(e);
        }
    }
}
