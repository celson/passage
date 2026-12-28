package app.passage.navigation

import java.net.URLEncoder

/**
 * Encodes a value for a route. The navigation library decodes it, once and as a URI: a space has
 * to be `%20`, and the screens must use the argument as it comes.
 */
internal fun routeArg(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
