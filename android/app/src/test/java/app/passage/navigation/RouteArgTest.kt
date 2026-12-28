package app.passage.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.URI

class RouteArgTest {

    @Test
    fun aPathSurvivesTheDecodingOfTheNavigationLibrary() {
        listOf("web/ana+loja@mail.com.age", "100%.age", "a%2Bb.age", "com espa\u00e7o & s\u00edmbolos?#=.age").forEach { path ->
            val encoded = routeArg(path)
            assertFalse('/' in encoded)
            // java.net.URI decodes like android.net.Uri: only %XX, leaving '+' alone
            assertEquals(path, URI("app:/$encoded").path.removePrefix("/"))
        }
    }
}
