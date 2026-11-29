package dev.pairsync.plugin.settings

import com.intellij.openapi.components.*
import dev.pairsync.protocol.validateProjectPath
import dev.pairsync.transport.websocket.WebSocketTransportConfig
import java.awt.Color
import java.net.URI
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Palette(val title: String, val accent: String, val second: String, val third: String) {
    PAIRSYNC("PairSync", "#9275ED", "#69A4FF", "#DF85C9"),
    DRACULA("Dracula-inspired", "#BD93F9", "#50FA7B", "#FF79C6"),
    NORD("Nord-inspired", "#88C0D0", "#A3BE8C", "#B48EAD"),
    CATPPUCCIN("Catppuccin-inspired", "#CBA6F7", "#89B4FA", "#F5C2E7"),
    TOKYO_NIGHT("Tokyo Night-inspired", "#7AA2F7", "#BB9AF7", "#9ECE6A"),
    GRUVBOX("Gruvbox-inspired", "#FABD2F", "#B8BB26", "#FB4934");

    override fun toString() = title
}

internal enum class Density { Compact, Comfortable }

private val hexColor = Regex("#[0-9a-fA-F]{6}")

internal fun colorFromHex(value: String): Color {
    require(hexColor.matches(value)) { "Enter a hexadecimal color such as #9275ED." }
    return Color.decode(value)
}

internal fun Color.hex() = "#%06X".format(rgb and 0xffffff)

internal data class Preferences(
    @JvmField var displayName: String = "",
    @JvmField var personalColor: String = "",
    @JvmField var accent: String = Palette.PAIRSYNC.accent,
    @JvmField var second: String = Palette.PAIRSYNC.second,
    @JvmField var third: String = Palette.PAIRSYNC.third,
    @JvmField var density: Density = Density.Compact,
    @JvmField var avatars: Boolean = true,
    @JvmField var showPresence: Boolean = true,
    @JvmField var showCursors: Boolean = true,
    @JvmField var cursorThickness: Int = 2,
    @JvmField var showLabels: Boolean = true,
    @JvmField var showSelections: Boolean = true,
    @JvmField var selectionOpacity: Int = 25,
    @JvmField var publishPresence: Boolean = true,
    @JvmField var followFileSwitches: Boolean = true,
    @JvmField var centerFollowedCaret: Boolean = false,
    @JvmField var showActiveFile: Boolean = true,
    @JvmField var chatNotify: Boolean = false,
    @JvmField var chatSound: Boolean = false,
    @JvmField var chatTimestamps: Boolean = true,
    @JvmField var chatUnread: Boolean = true,
    @JvmField var enterSends: Boolean = true,
    @JvmField var chatHistory: Int = 200,
    @JvmField var relayUrl: String = "ws://127.0.0.1:8080/ws",
    @JvmField var connectSeconds: Int = 10,
    @JvmField var requestSeconds: Int = 5,
    @JvmField var heartbeatSeconds: Int = 15,
    @JvmField var heartbeatTimeoutSeconds: Int = 5,
    @JvmField var diagnostics: Boolean = false,
) {
    fun withPalette(palette: Palette) = copy(accent = palette.accent, second = palette.second, third = palette.third)

    fun validated(): Preferences {
        require(displayName.length <= 80 && displayName.none(Char::isISOControl)) { "Display names support up to 80 characters." }
        if (personalColor.isNotEmpty()) colorFromHex(personalColor)
        listOf(accent, second, third).forEach(::colorFromHex)
        require(cursorThickness in 1..5 && selectionOpacity in 5..70) { "Cursor thickness or selection opacity is outside its range." }
        require(chatHistory in 25..500) { "Chat history allows 25 to 500 messages." }
        validateRelayUrl(relayUrl)
        require(connectSeconds in 1..120 && requestSeconds in 1..120 &&
            heartbeatSeconds in 5..120 && heartbeatTimeoutSeconds in 1..120) { "Connection timings are outside their ranges." }
        return this
    }

    fun transport() = WebSocketTransportConfig(connectTimeout = connectSeconds.seconds,
        requestTimeout = requestSeconds.seconds, heartbeatInterval = heartbeatSeconds.seconds,
        heartbeatTimeout = heartbeatTimeoutSeconds.seconds)

    fun name() = displayName.ifBlank { System.getProperty("user.name").orEmpty().filterNot(Char::isISOControl).take(80) }
        .ifBlank { "Developer" }
}

internal fun validateRelayUrl(value: String): URI {
    val uri = runCatching { URI(value) }.getOrNull()
    require(uri != null && uri.scheme in setOf("ws", "wss") && uri.host != null && uri.userInfo == null &&
        uri.fragment == null && uri.rawQuery == null && (uri.port == -1 || uri.port in 1..65535)) {
        "Enter a ws:// or wss:// relay URL with no credentials, query, or fragment."
    }
    return uri
}

@Service(Service.Level.APP)
@State(name = "PairSyncPreferences", storages = [Storage("PairSync.xml", roamingType = RoamingType.DISABLED)])
internal class PairSyncSettings : PersistentStateComponent<Preferences> {
    private val current = MutableStateFlow(Preferences())
    val changes = current.asStateFlow()

    override fun getState() = current.value.copy()
    override fun loadState(state: Preferences) {
        current.value = runCatching { state.validated().copy() }.getOrDefault(Preferences())
    }

    fun apply(settings: Preferences) {
        current.value = settings.validated().copy()
    }

    companion object {
        fun get() = service<PairSyncSettings>()
    }
}

internal fun exclusions(value: String): Set<String> {
    require(value.length <= 4_096) { "Sharing exclusions are too long." }
    return value.split(';').map(String::trim).filter(String::isNotEmpty).onEach(::validateProjectPath).toSet()
}

internal data class ProjectPreferences(@JvmField var excludedPaths: String = "")

@Service(Service.Level.PROJECT)
@State(name = "PairSyncProjectPreferences", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class PairSyncProjectSettings : PersistentStateComponent<ProjectPreferences> {
    private var settings = ProjectPreferences()
    override fun getState() = settings.copy()
    override fun loadState(state: ProjectPreferences) {
        settings = runCatching { exclusions(state.excludedPaths); state.copy() }.getOrDefault(ProjectPreferences())
    }

    fun apply(value: String) {
        exclusions(value)
        settings = ProjectPreferences(value)
    }
}

