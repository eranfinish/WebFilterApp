package com.webfilter.agent.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ANDROID-PLAN 2026-11-20 condition: every socket of the app goes through `protect` or through the tunnel.
 *  - Inside `vpn/` the ONLY file that may create a socket is ProtectedSockets (in Net.kt), which binds then protects.
 *  - Nowhere in the app's own modules may code bind a socket to a Network or the process to a Network: for our uid
 *    that leaves the tunnel AND lockdown (spike A0.2b, Q3: "bound-to-Wi-Fi: outside the tunnel under lockdown").
 * Other code (hub-client's HTTP client) opens plain sockets: those go through the tunnel, which is safe.
 */
class ProtectRuleTest {
    private val moduleDir: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "src/main").isDirectory }
    private fun sources(root: File): List<File> =
        if (!root.isDirectory) emptyList() else root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()

    private fun strip(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").lines().joinToString("\n") { it.substringBefore("//") }

    @Test fun onlyProtectedSocketsCreatesSocketsInTheTunnelPackage() {
        val dir = File(moduleDir, "src/main/java/com/webfilter/agent/vpn")
        val forbidden = Regex(
            "SocketChannel\\.open|DatagramChannel\\.open|ServerSocketChannel\\.open|\\bSocket\\(|DatagramSocket\\(|ServerSocket\\(|" +
                "MulticastSocket\\(|\\.openConnection\\(|HttpURLConnection|OkHttp|socketFactory|SocketFactory",
        )
        val offenders = sources(dir).filter { it.name != "Net.kt" }.filter { forbidden.containsMatchIn(strip(it.readText())) }
        assertTrue("sockets must come from ProtectedSockets: $offenders", offenders.isEmpty())
        val net = strip(File(dir, "Net.kt").readText())
        // inside ProtectedSockets: bind comes before protect, and a failed protect throws
        for (open in listOf("SocketChannel.open()", "DatagramChannel.open()")) {
            val i = net.indexOf(open)
            assertTrue(open, i >= 0)
            val body = net.substring(i, net.indexOf("throw e", i))
            assertTrue(open, body.indexOf(".bind(null)") in 0 until body.indexOf("protector.protect"))
            assertTrue(open, body.contains("throw ProtectFailedException"))
        }
    }

    @Test fun nothingBindsToANetworkOrLeavesTheTunnel() {
        val roots = listOf("src/main", "../hub-client/src/main", "../core/src/main").map { File(moduleDir, it) }
        val forbidden = Regex("bindSocket|bindProcessToNetwork|setProcessDefaultNetwork|\\.getSocketFactory\\(\\)|network\\.socketFactory|Network\\.openConnection|bindToNetwork|setNetwork\\(")
        val offenders = roots.flatMap { sources(it) }.filter { forbidden.containsMatchIn(strip(it.readText())) }
        assertTrue("bound to a Network: $offenders", offenders.isEmpty())
        assertTrue(roots.flatMap { sources(it) }.size > 5) // the scan really saw sources
    }

    @Test fun theScannerCatchesWhatItShould() {
        val sample = "val s = Socket(); net.bindSocket(s)"
        assertTrue(Regex("\\bSocket\\(").containsMatchIn(sample))
        assertEquals("", strip("// bindSocket in a comment").trim())
    }
}
