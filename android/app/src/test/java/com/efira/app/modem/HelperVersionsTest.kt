package com.efira.app.modem

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The app stops a running helper whose version differs from the one it expects, so a helper bumped without the app's
 * constant is stopped on every connect and the modem is never read. Each constant must equal its helper's source.
 */
class HelperVersionsTest {
    private val helpers = File("../modemd")
    private val sources = File("src/main/java")

    private fun helper(file: String, name: String): String =
        Regex("""#define $name "([^"]+)"""").find(File(helpers, file).readText())?.groupValues?.get(1)
            ?: error("no $name in $file")

    private fun app(file: String, name: String): String {
        val source = sources.walkTopDown().single { it.name == file }
        return Regex("""const val $name = "([^"]+)"""").find(source.readText())?.groupValues?.get(1)
            ?: error("no $name in $file")
    }

    @Test
    fun theAppExpectsTheHelpersItBundles() {
        assertEquals(helper("efira-diagd.c", "HELPER_VERSION"), app("QualcommSource.kt", "DIAG_HELPER_VERSION"))
        assertEquals(helper("efira-qmid.c", "VERSION"), app("QualcommSource.kt", "QMI_HELPER_VERSION"))
        assertEquals(helper("efira-sdmd.c", "VERSION"), app("ShannonSource.kt", "HELPER_VERSION"))
        assertEquals(helper("efira-mtkd.c", "VERSION"), app("MediatekSource.kt", "HELPER_VERSION"))
        assertEquals(helper("efira-unisocd.c", "VERSION"), app("UnisocSource.kt", "HELPER_VERSION"))
    }
}
