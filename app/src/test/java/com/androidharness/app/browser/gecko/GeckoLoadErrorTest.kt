package com.androidharness.app.browser.gecko

import com.androidharness.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mozilla.geckoview.WebRequestError

class GeckoLoadErrorTest {
    private fun error(code: Int) = WebRequestError(code, WebRequestError.ERROR_CATEGORY_NETWORK)

    @Test fun `unknown host maps to its reason`() {
        assertEquals(
            R.string.gecko_browser_error_unknown_host,
            loadErrorMessageRes(error(WebRequestError.ERROR_UNKNOWN_HOST)),
        )
    }

    @Test fun `connection refused maps to its reason`() {
        assertEquals(
            R.string.gecko_browser_error_connection_refused,
            loadErrorMessageRes(error(WebRequestError.ERROR_CONNECTION_REFUSED)),
        )
    }

    @Test fun `timeout maps to its reason`() {
        assertEquals(
            R.string.gecko_browser_error_timeout,
            loadErrorMessageRes(error(WebRequestError.ERROR_NET_TIMEOUT)),
        )
    }

    @Test fun `offline maps to its reason`() {
        assertEquals(
            R.string.gecko_browser_error_offline,
            loadErrorMessageRes(error(WebRequestError.ERROR_OFFLINE)),
        )
    }

    @Test fun `certificate failures share the secure-connection reason`() {
        assertEquals(
            R.string.gecko_browser_error_secure,
            loadErrorMessageRes(error(WebRequestError.ERROR_SECURITY_BAD_CERT)),
        )
        assertEquals(
            R.string.gecko_browser_error_secure,
            loadErrorMessageRes(error(WebRequestError.ERROR_SECURITY_SSL)),
        )
    }

    @Test fun `bad address maps to its reason`() {
        assertEquals(
            R.string.gecko_browser_error_bad_address,
            loadErrorMessageRes(error(WebRequestError.ERROR_MALFORMED_URI)),
        )
    }

    @Test fun `an unmapped code falls back to the generic reason`() {
        assertEquals(
            R.string.gecko_browser_error_failed,
            loadErrorMessageRes(error(999_999)),
        )
    }
}
