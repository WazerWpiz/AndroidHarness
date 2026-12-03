package com.androidharness.app.browser.gecko

import com.androidharness.app.R
import org.mozilla.geckoview.WebRequestError

/**
 * Short reason for a Gecko load failure, as a string resource.
 *
 * Pure and free of Android types apart from the resource id, so a plain JVM
 * test can cover the mapping. The screen resolves the id only when it shows
 * the error, which keeps every user-visible word in strings.xml.
 */
internal fun loadErrorMessageRes(error: WebRequestError): Int = when (error.code) {
    WebRequestError.ERROR_UNKNOWN_HOST -> R.string.gecko_browser_error_unknown_host
    WebRequestError.ERROR_CONNECTION_REFUSED -> R.string.gecko_browser_error_connection_refused
    WebRequestError.ERROR_NET_TIMEOUT -> R.string.gecko_browser_error_timeout
    WebRequestError.ERROR_OFFLINE -> R.string.gecko_browser_error_offline
    WebRequestError.ERROR_NET_INTERRUPT,
    WebRequestError.ERROR_NET_RESET,
    -> R.string.gecko_browser_error_interrupted
    WebRequestError.ERROR_REDIRECT_LOOP -> R.string.gecko_browser_error_redirect
    WebRequestError.ERROR_MALFORMED_URI -> R.string.gecko_browser_error_bad_address
    WebRequestError.ERROR_UNKNOWN_PROTOCOL -> R.string.gecko_browser_error_protocol
    WebRequestError.ERROR_SECURITY_SSL,
    WebRequestError.ERROR_SECURITY_BAD_CERT,
    WebRequestError.ERROR_BAD_HSTS_CERT,
    -> R.string.gecko_browser_error_secure
    WebRequestError.ERROR_PORT_BLOCKED -> R.string.gecko_browser_error_port
    WebRequestError.ERROR_FILE_NOT_FOUND -> R.string.gecko_browser_error_file_missing
    WebRequestError.ERROR_FILE_ACCESS_DENIED -> R.string.gecko_browser_error_file_denied
    WebRequestError.ERROR_HTTPS_ONLY -> R.string.gecko_browser_error_https_only
    WebRequestError.ERROR_CORRUPTED_CONTENT,
    WebRequestError.ERROR_INVALID_CONTENT_ENCODING,
    -> R.string.gecko_browser_error_damaged
    WebRequestError.ERROR_PROXY_CONNECTION_REFUSED,
    WebRequestError.ERROR_UNKNOWN_PROXY_HOST,
    -> R.string.gecko_browser_error_proxy
    else -> R.string.gecko_browser_error_failed
}
