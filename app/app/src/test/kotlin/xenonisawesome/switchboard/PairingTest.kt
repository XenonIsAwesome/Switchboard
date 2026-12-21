package xenonisawesome.switchboard

import org.junit.Assert.*
import org.junit.Test
import xenonisawesome.switchboard.core.*

class PairingTest {
    private val key = b64u(ByteArray(32) { 7 })
    private val link = "switchboard://pair?server=https%3A%2F%2Fsb.example.org&token=sbe_abc&gateway=gw_1&key=$key&s=sec&name=my+gateway"

    @Test fun parsesLinkAppLinkAndTextCode() {
        val a = PairingParser.parse(link)!!
        assertEquals("https://sb.example.org", a.server); assertEquals("sbe_abc", a.token); assertEquals("gw_1", a.gatewayId)
        assertEquals(key, a.gatewayKey); assertEquals("sec", a.secret); assertEquals("my gateway", a.gatewayName)
        assertEquals(a, PairingParser.parse(link.replace("switchboard://pair?", "https://sb.example.org/pair#")))      // offer in the fragment
        assertNull(PairingParser.parse(link.replace("switchboard://pair", "https://sb.example.org/pair")))               // never from a query a server would receive
        val json = """{"v":1,"server":"https://sb.example.org","token":"sbe_abc","gateway":"gw_1","key":"$key","s":"sec","name":"my gateway"}"""
        assertEquals(a, PairingParser.parse("SBP1-" + b64u(json.toByteArray())))
    }

    @Test fun rejectsBadOffers() {
        assertNull(PairingParser.parse("hello"))
        assertNull(PairingParser.parse(link.replace("&s=sec", "")))
        assertNull(PairingParser.parse(link.replace(key, "short")))
        assertNull(PairingParser.parse(link.replace("https%3A%2F%2Fsb.example.org", "ftp%3A%2F%2Fx")))
        assertNull(PairingParser.parse("SBP1-%%%"))
    }
}
