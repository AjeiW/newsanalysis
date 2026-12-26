package cn.newsanalysis.brief

import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceTest {
    @Test fun actualWindowNotDeviceTypeDeterminesLayout() {
        assertTrue(splitWindow(1164, 1f))
        assertTrue(splitWindow(840, 1f))
        assertFalse(splitWindow(777, 1f))
        assertFalse(splitWindow(390, 1f))
        assertFalse(splitWindow(850, 1.3f))
    }

    @Test fun healthRequiresCompatibleServerAndDatabase() {
        val ok = JSONObject("""{"service":"brief","api":1,"status":"ok"}""")
        assertTrue(serviceStatus(ok).available)
        for ((key, value) in listOf("api" to 2, "service" to "other", "status" to "unavailable")) {
            assertFalse(serviceStatus(JSONObject(ok.toString()).put(key, value)).available)
        }
        assertFalse(serviceStatus(JSONObject()).available)
        assertTrue(connectionHint(IOException(), true).contains("USB"))
        assertFalse(connectionHint(IOException(), false).contains("USB"))
        assertTrue(connectionHint(SocketTimeoutException(), false).contains("超时"))
        assertTrue(connectionHint(SSLException("internal"), false).contains("证书"))
        assertTrue(connectionHint(RequestError(404, ""), false).contains("版本"))
        assertTrue(connectionHint(RequestError(503, ""), true).contains("暂时不可用"))
    }

    @Test fun invalidAddressesDoNotTriggerRequests() {
        assertTrue(validEmail("  Example+me@demo.org "))
        for (value in listOf("", "foo@", "abc@domain", "a b@domain.org", "a".repeat(255) + "@a.cc"))
            assertFalse(validEmail(value))
    }
}
