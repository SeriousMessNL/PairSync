package dev.pairsync.plugin.settings

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadFeature
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** This allowlist is the complete export format. It deliberately omits profile and connection fields. */
internal object CustomizationJson {
    private val json = JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    const val MAX_BYTES = 8_192

    fun export(settings: Preferences): ByteArray = ByteArrayOutputStream().use { bytes ->
        json.createGenerator(bytes).use { out ->
            out.useDefaultPrettyPrinter()
            out.writeStartObject()
            out.writeNumberField("version", 1)
            out.writeStringField("accent", settings.accent)
            out.writeStringField("second", settings.second)
            out.writeStringField("third", settings.third)
            out.writeStringField("density", settings.density.name)
            out.writeBooleanField("avatars", settings.avatars)
            out.writeBooleanField("showPresence", settings.showPresence)
            out.writeBooleanField("showCursors", settings.showCursors)
            out.writeNumberField("cursorThickness", settings.cursorThickness)
            out.writeBooleanField("showLabels", settings.showLabels)
            out.writeBooleanField("showSelections", settings.showSelections)
            out.writeNumberField("selectionOpacity", settings.selectionOpacity)
            out.writeEndObject()
        }
        bytes.toByteArray()
    }

    fun read(path: Path, current: Preferences): Preferences =
        Files.newInputStream(path).use { decode(it.readNBytes(MAX_BYTES + 1), current) }

    fun decode(bytes: ByteArray, current: Preferences): Preferences {
        require(bytes.size <= MAX_BYTES) { "Customization files must be 8 KiB or smaller." }
        var version: Int? = null
        var result = current
        try {
            json.createParser(bytes).use { input ->
                require(input.nextToken() == JsonToken.START_OBJECT)
                while (input.nextToken() == JsonToken.FIELD_NAME) {
                    val field = input.currentName()
                    val token = input.nextToken()
                    fun string(): String {
                        require(token == JsonToken.VALUE_STRING)
                        return input.text
                    }
                    fun integer(): Int {
                        require(token == JsonToken.VALUE_NUMBER_INT)
                        return input.intValue
                    }
                    fun flag(): Boolean {
                        require(token == JsonToken.VALUE_TRUE || token == JsonToken.VALUE_FALSE)
                        return input.booleanValue
                    }
                    result = when (field) {
                        "version" -> { version = integer(); result }
                        "accent" -> result.copy(accent = string())
                        "second" -> result.copy(second = string())
                        "third" -> result.copy(third = string())
                        "density" -> result.copy(density = Density.valueOf(string()))
                        "avatars" -> result.copy(avatars = flag())
                        "showPresence" -> result.copy(showPresence = flag())
                        "showCursors" -> result.copy(showCursors = flag())
                        "cursorThickness" -> result.copy(cursorThickness = integer())
                        "showLabels" -> result.copy(showLabels = flag())
                        "showSelections" -> result.copy(showSelections = flag())
                        "selectionOpacity" -> result.copy(selectionOpacity = integer())
                        else -> error("Unsupported customization field")
                    }
                }
                require(input.currentToken() == JsonToken.END_OBJECT && input.nextToken() == null)
            }
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid customization JSON. Check the field names and value types.", error)
        }
        require(version == 1) { "Unsupported or missing customization format version." }
        return result.validated()
    }
}

