import androidx.compose.ui.window.ComposeViewport
import kotlinx.browser.document
import org.meshtastic.mqtt.sample.App

fun main() {
    val root = document.getElementById("root") ?: return
    ComposeViewport(root) {
        App()
    }
}
