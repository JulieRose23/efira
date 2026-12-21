package com.efira.app.modem.qc

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Unreadable helper replies, and helper failures as the reading loop maps them: none crashes the app. */
class RootHelperTest {
    @Test
    fun aReplyIsReadAsJson() {
        assertEquals(42, helperReply("efira-sdmd", """{"ok":true,"n":42}""").optInt("n"))
    }

    /** Raw stream bytes read as a line: an I/O failure that doesn't echo the bytes. */
    @Test
    fun aReplyThatIsNotJsonIsAnIoFailure() {
        for (line in listOf("\u0000\u0010ÿ  \u0007", "", "[1,2]", "ok")) {
            try {
                helperReply("efira-sdmd", line)
                fail("read: $line")
            } catch (failure: IOException) {
                assertTrue(failure.message!!.startsWith("efira-sdmd sent a reply that is not JSON (${line.length} characters)"))
                assertFalse(line.isNotBlank() && line in failure.message!!)
            }
        }
    }

    @Test
    fun aHelperThatBrokeOffIsLost() {
        val lost = asRootFailure(IOException("efira-sdmd not connected")) as RootFailure
        assertEquals(RootFailure.Reason.LOST, lost.reason)
        assertEquals("efira-sdmd not connected", lost.message)
        assertEquals(RootFailure.Reason.LOST, (asRootFailure(IOException()) as RootFailure).reason)
        assertEquals(RootFailure.Reason.LOST, (asRootFailure(JSONException("No value for nr")) as RootFailure).reason)
    }

    @Test
    fun aRootFailureStaysWhatItWas() {
        val busy = RootFailure(RootFailure.Reason.BUSY, "com.efira.app reads the modem")
        assertSame(busy, asRootFailure(busy))
        val none = RootFailure(RootFailure.Reason.NO_HELPER, "efira-sdmd unreachable")
        assertSame(none, asRootFailure(none))
    }

    /** A bug isn't a lost helper: it propagates unchanged (and the crash record captures it). */
    @Test
    fun anythingElseIsLetThrough() {
        val bug = IllegalStateException("decoder")
        assertSame(bug, asRootFailure(bug))
    }

    /** No way to libdiag.so and no DIAG service on QRTR: the helper's last reasons, without the linker's warning. */
    @Test
    fun aHelperThatGaveUpSaysWhy() {
        val stderr = """
            $LINKER_WARNING
            dlopen libdiag: dlopen failed: library "/vendor/lib64/libdiag.so" needed or dlopened by "/data/data/com.efira.app/files/modem/efira-diagd" is not accessible for the namespace "(default)"
            sphal namespace: dlopen failed: library "libcrypto.so" not found: needed by /vendor/lib64/libdiag.so in namespace sphal
            vendor search path: dlopen failed: library "libssl.so" not found: needed by /vendor/lib64/libdiag.so in namespace (default)
            libdiag.so did not open: dlopen failed: library "libssl.so" not found: needed by /vendor/lib64/libdiag.so in namespace (default)
            QRTR: no DIAG command server of the modem (service 4097, instance 0) among the 3 named
            QRTR: instance 1 at 0:16385
            QRTR: instance 2 at 0:16386
            QRTR: instance 3 at 3:2
        """.trimIndent()
        assertEquals(
            "sphal namespace: dlopen failed: library \"libcrypto.so\" not found: needed by /vendor/lib64/libdiag.so in namespace sphal; " +
                "libdiag.so did not open: dlopen failed: library \"libssl.so\" not found: needed by /vendor/lib64/libdiag.so in namespace (default); " +
                "QRTR: no DIAG command server of the modem (service 4097, instance 0) among the 3 named",
            helperSaid(stderr),
        )
    }

    /** The library opened by a later way, but the kernel has no DIAG driver. */
    @Test
    fun aMissingDriverIsNamed() {
        val stderr = "$LINKER_WARNING\nDiag_LSM_Init failed, and there is no /dev/diag\nQRTR is out of reach: Permission denied\n"
        assertEquals("Diag_LSM_Init failed, and there is no /dev/diag; QRTR is out of reach: Permission denied", helperSaid(stderr))
    }

    @Test
    fun linkerWarningsAloneSayNothing() {
        assertEquals("", helperSaid("$LINKER_WARNING\n\n"))
        assertEquals("", helperSaid(""))
    }

    @Test
    fun routesNotTriedAreLeftOut() {
        assertEquals(
            "vendor search path: not available (no libdl_android)",
            helperSaid("dlopen libdiag: skipped\nsphal namespace: skipped\nvendor search path: not available (no libdl_android)"),
        )
    }

    /** A 64-bit helper on a 32-bit phone: the shell's own line. */
    @Test
    fun aShellErrorIsKept() {
        val said = "/data/user/0/com.efira.app/files/modem/efira-diagd: syntax error: unexpected '('"
        assertEquals(said, helperSaid("$said\n"))
    }

    @Test
    fun aLongLastLineIsCut() {
        val said = helperSaid("first\n" + "x".repeat(1000))
        assertEquals(400, said.length)
        assertTrue(said.endsWith("x…"))
    }

    private companion object {
        /** The linker's warning on a dlopen refused in the default namespace (its permitted paths shortened). */
        const val LINKER_WARNING = "WARNING: linker: library \"/vendor/lib64/libdiag.so\" (\"/vendor/lib64/libdiag.so\") needed or dlopened by " +
            "\"/data/data/com.efira.app/files/modem/efira-diagd\" is not accessible for the namespace: [name=\"(default)\", ld_library_paths=\"\", " +
            "default_library_paths=\"/system/lib64:/system_ext/lib64\", permitted_paths=\"/system/lib64/drm:/system/lib64/extractors:/system/lib64/hw:" +
            "/system_ext/lib64:/system/framework:/system/app:/system/priv-app:/data:/mnt/expand:/apex/com.android.runtime/lib64/bionic:/system/lib64/bootstrap\"]"
    }
}
