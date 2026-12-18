package dev.langchain4j.internal

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.json.shouldEqualSpecifiedJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.Period
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

internal class JacksonJsonCodecTest {
    internal data class ServiceResponse(
        val status: String,
        @JsonProperty("is_success")
        val isSuccess: Boolean
    )

    internal data class WithInstant(
        val instant: Instant
    )

    internal data class JavaTimeResponse(
        val instant: Instant,
        val offsetDateTime: OffsetDateTime,
        val zonedDateTime: ZonedDateTime,
        val duration: Duration,
        val period: Period
    )

    internal data class NumericJavaTimeResponse(
        val instant: Instant,
        val offsetDateTime: OffsetDateTime,
        val zonedDateTime: ZonedDateTime,
        val duration: Duration
    )

    private val subject = JacksonJsonCodec()

    @Test
    fun `Should create with provided ObjectMapper`() {
        val providedMapper: ObjectMapper = mock()
        val codec = JacksonJsonCodec(providedMapper)
        codec.objectMapper shouldBeSameInstanceAs providedMapper
        verifyNoInteractions(providedMapper)
    }

    @Test
    fun `Should find and register modules on startup`() {
        val registeredModuleIds = subject.objectMapper.registeredModuleIds
        registeredModuleIds shouldContain "com.fasterxml.jackson.module.kotlin.KotlinModule"
        registeredModuleIds shouldContain "langchain4j-module" // custom module
    }

    @Test
    fun `Should deserialize Kotlin data classes`() {
        val result =
            subject.fromJson(
                // language=json
                """{"status": "ok", "is_success": true}""",
                ServiceResponse::class.java
            )
        result shouldBe ServiceResponse("ok", true)
    }

    @Test
    fun `Should serialize Kotlin data classes`() {
        val jsonString = subject.toJson(ServiceResponse("ok", true))
        // language=json
        jsonString shouldEqualSpecifiedJson
            """
            {
              "status" : "ok",
              "is_success" : true
            }
            """.trimIndent()
    }

    @Test
    fun `Should serialize java time types as ISO strings`() {
        val response = JavaTimeResponse(
            Instant.parse("2026-08-20T09:30:15.123Z"),
            OffsetDateTime.parse("2026-08-20T11:30:15.123+02:00"),
            ZonedDateTime.parse("2026-08-20T11:30:15.123+02:00[Europe/Paris]"),
            Duration.ofMinutes(90),
            Period.ofDays(3)
        )

        // language=json
        subject.toJson(response) shouldEqualSpecifiedJson
            """
            {
              "instant" : "2026-08-20T09:30:15.123Z",
              "offsetDateTime" : "2026-08-20T11:30:15.123+02:00",
              "zonedDateTime" : "2026-08-20T11:30:15.123+02:00",
              "duration" : "PT1H30M",
              "period" : "P3D"
            }
            """.trimIndent()
    }

    @Test
    fun `Should deserialize java time types from ISO strings`() {
        val expected = JavaTimeResponse(
            Instant.parse("2026-08-20T09:30:15.123Z"),
            OffsetDateTime.parse("2026-08-20T11:30:15.123+02:00"),
            ZonedDateTime.parse("2026-08-20T11:30:15.123+02:00[Europe/Paris]"),
            Duration.ofMinutes(90),
            Period.ofDays(3)
        )

        // language=json
        val json = """
            {
              "instant" : "2026-08-20T09:30:15.123Z",
              "offsetDateTime" : "2026-08-20T11:30:15.123+02:00",
              "zonedDateTime" : "2026-08-20T11:30:15.123+02:00[Europe/Paris]",
              "duration" : "PT1H30M",
              "period" : "P3D"
            }
            """.trimIndent()

        subject.fromJson(json, JavaTimeResponse::class.java) shouldBe expected
    }

    @Test
    fun `Should deserialize numeric java time values`() {
        // language=json
        val json = """
            {
              "instant" : 1787218215.123,
              "offsetDateTime" : 1787218215.123,
              "zonedDateTime" : 1787218215.123,
              "duration" : 5400.0
            }
            """.trimIndent()

        val result = subject.fromJson(json, NumericJavaTimeResponse::class.java)

        val expectedInstant = Instant.parse("2026-08-20T09:30:15.123Z")
        result.instant shouldBe expectedInstant
        result.offsetDateTime shouldBe OffsetDateTime.parse("2026-08-20T09:30:15.123Z")
        result.zonedDateTime shouldBe ZonedDateTime.parse("2026-08-20T09:30:15.123Z")
        result.duration shouldBe Duration.ofMinutes(90)
    }

    @Test
    fun `Should fail on an invalid instant`() {
        val exception = shouldThrow<RuntimeException> {
            subject.fromJson("""{"instant":"not-an-instant"}""", WithInstant::class.java)
        }
        val cause = exception.cause
        cause.shouldBeInstanceOf<JsonMappingException>()
        val parseException = cause.cause
        parseException.shouldBeInstanceOf<DateTimeParseException>()
    }
}
