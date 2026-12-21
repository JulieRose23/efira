package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The signalling filter's kinds, their tree and selection state, on fake messages. */
class L3KindsTest {
    private var number = 0L

    private fun message(layer: L3Layer, name: String, channel: String? = null, detail: String? = null) =
        L3Message(++number, 1_000, 1, layer, null, channel, name, detail, null, null, ByteArray(0))

    private val tree = L3Kinds.tree(emptyList())
    private val nr = tree.first { it.group == L3Group.NR_RRC }
    private val nrDlDcch = nr.subs.first { it.title == "DL-DCCH" }
    private val reconfiguration = nrDlDcch.kinds.first { it.name == "RRC Reconfiguration" }
    private val release = nrDlDcch.kinds.first { it.name == "RRC Release" }

    @Test
    fun sortsMessagesIntoGroups() {
        assertEquals(L3Kind(L3Group.NAS, "MM5G", "Service Accept"), L3Kinds.of(message(L3Layer.NR_MM, "Service Accept")))
        assertEquals(L3Kind(L3Group.LTE_RRC, "UL-DCCH", "Measurement Report"), L3Kinds.of(message(L3Layer.LTE_RRC, "Measurement Report", "UL-DCCH")))
        assertEquals(L3Kind(L3Group.NR_RRC, L3Kinds.PDU, "Radio Bearer Config (PDU)"), L3Kinds.of(message(L3Layer.NR_RRC, "Radio Bearer Config (PDU)")))
        // A SIP response goes under the method it answers.
        assertEquals(L3Kind(L3Group.IMS, "", "INVITE"), L3Kinds.of(message(L3Layer.SIP, "180 Ringing", detail = "INVITE")))
        assertEquals(L3Kind(L3Group.IMS, "", "BYE"), L3Kinds.of(message(L3Layer.SIP, "BYE")))
    }

    @Test
    fun treeHasTheCatalogueAndWhatCameBesides() {
        // CDMA / 1xEV only once a message of it came.
        assertEquals(listOf("NAS", "RRC GERAN", "RRC UMTS", "RRC EUTRA", "RRC NR", "IMS", "LPP / ULP", "PC5 / V2X"), tree.map { it.group.title })
        // NAS protocol order, including 2G/3G's.
        assertEquals(listOf("MM5G", "SM5G", "CC", "MM", "GMM", "EMM", "ESM", "SMS", "SM", "SS"), tree[0].subs.map { it.title })
        assertEquals(listOf("DL-DCCH", "UL-DCCH", "DL-CCCH", "UL-CCCH", "PCCH", "BCCH-BCH", "BCCH-FACH"), tree[2].subs.map { it.title })
        assertEquals(listOf("RR", "RMAC"), tree[1].subs.map { it.title })
        assertTrue(nrDlDcch.kinds.map { it.name } == nrDlDcch.kinds.map { it.name }.sortedWith(String.CASE_INSENSITIVE_ORDER))
        // NR configuration pieces a Qualcomm modem logs separately.
        assertEquals(
            listOf("Meas Result SCG-Failure (PDU)", "Radio Bearer Config (PDU)", "RRC Reconfiguration (PDU)", "RRC Reconfiguration Complete (PDU)"),
            nr.subs.first { it.title == L3Kinds.PDU }.kinds.map { it.name },
        )
        assertTrue(nr.subs.first { it.title == "BCCH-DL-SCH" }.kinds.any { it.name == "SIB5" })
        val seen = listOf(L3Kind(L3Group.NR_RRC, L3Kinds.PDU, "NR RRC 7"), L3Kind(L3Group.LTE_RRC, "SC-MCCH", "SC-MCCH"), L3Kind(L3Group.IMS, "", "200 OK"))
        val grown = L3Kinds.tree(seen)
        assertTrue(grown.first { it.group == L3Group.NR_RRC }.subs.first { it.title == L3Kinds.PDU }.kinds.any { it.name == "NR RRC 7" })
        assertEquals("SC-MCCH", grown.first { it.group == L3Group.LTE_RRC }.subs.last().title)
        assertEquals("200 OK", grown.first { it.group == L3Group.IMS }.subs.single().kinds.last().name)
        val withCdma = L3Kinds.tree(listOf(L3Kind(L3Group.CDMA, "R-ACH", "Registration")))
        assertEquals(listOf("NAS", "RRC GERAN", "RRC UMTS", "CDMA / 1xEV", "RRC EUTRA", "RRC NR", "IMS", "LPP / ULP", "PC5 / V2X"), withCdma.map { it.group.title })
        assertTrue(withCdma.first { it.group == L3Group.CDMA }.subs.any { it.title == "1xEV-CC" })
    }

    @Test
    fun searchNeedsEveryWord() {
        val words = L3Kinds.words("  nr  RECONF ")
        assertEquals(listOf("nr", "reconf"), words)
        assertTrue(L3Kinds.matches(message(L3Layer.NR_RRC, "RRC Reconfiguration", "DL-DCCH"), words))
        assertFalse(L3Kinds.matches(message(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", "DL-DCCH"), words))
        assertTrue(L3Kinds.matches(message(L3Layer.LTE_RRC, "RRC Connection Release", "DL-DCCH", detail = "other"), L3Kinds.words("release other")))
    }

    @Test
    fun kindsFoundByWordStarts() {
        val caps = L3Kinds.find(tree, L3Kinds.words("ue ca"))
        // Every RAT's, in the tree's order; "ue" does not match inside "Request".
        assertEquals(
            listOf(
                "RRC UMTS|DL-DCCH|UE Capability Enquiry", "RRC UMTS|DL-DCCH|UE Capability Information Confirm", "RRC UMTS|UL-DCCH|UE Capability Information",
                "RRC EUTRA|DL-DCCH|UE Capability Enquiry", "RRC EUTRA|UL-DCCH|UE Capability Information",
                "RRC EUTRA|DL-DCCH-NB|UE Capability Enquiry-NB", "RRC EUTRA|UL-DCCH-NB|UE Capability Information-NB",
                "RRC NR|DL-DCCH|UE Capability Enquiry", "RRC NR|UL-DCCH|UE Capability Information",
                "PC5 / V2X|SCCH-NR|UE Capability Enquiry Sidelink", "PC5 / V2X|SCCH-NR|UE Capability Information Sidelink",
            ),
            caps.map { "${it.group.title}|${it.sub}|${it.name}" },
        )
        // The layer label the message search knows ("lte"), and a channel with a hyphen.
        assertEquals(caps.filter { it.group == L3Group.LTE_RRC }, L3Kinds.find(tree, L3Kinds.words("LTE ue cap")))
        assertEquals(nrDlDcch.kinds, L3Kinds.find(tree, L3Kinds.words("nr dl-dcch")))
        assertEquals(nrDlDcch.kinds, L3Kinds.find(tree, L3Kinds.words("rrc nr dcch")).filter { it.sub == "DL-DCCH" })
        assertTrue(L3Kinds.find(tree, L3Kinds.words("sip invite")).single().group == L3Group.IMS)
        assertEquals(emptyList<L3Kind>(), L3Kinds.find(tree, emptyList()))
        assertEquals(emptyList<L3Kind>(), L3Kinds.find(tree, L3Kinds.words("apability")))
    }

    @Test
    fun onlyTheFoundKindsShown() {
        val caps = L3Kinds.find(tree, L3Kinds.words("ue cap"))
        val only = L3Filter.only(tree, caps)
        assertTrue(only.showsOnly(tree, caps))
        assertTrue(caps.none(only::hides))
        assertTrue(only.hides(release))
        // Groups without one stay hidden whole, kinds first seen later too.
        assertTrue(only.hides(L3Kind(L3Group.NAS, "EMM", "Something New")))
        assertTrue("NAS|*" in only.hidden && "IMS|*" in only.hidden && "GERAN|*" in only.hidden)
        assertFalse(L3Filter(emptySet()).showsOnly(tree, caps))
        // Hidden again: nothing shown, as group wildcards.
        assertEquals(L3Filter.NONE.hidden, only.hiding(tree, caps).hidden)
        assertTrue(L3Filter.NONE.showsOnly(tree, emptyList()))
        assertFalse(L3Filter(emptySet()).showsOnly(tree, emptyList()))
    }

    @Test
    fun foundKindsHiddenAndShownLeaveTheRest() {
        val sibs = L3Kinds.find(tree, L3Kinds.words("rrc nr sib"))
        assertEquals((1..9).map { "SIB$it" } + "Dedicated SIB Request", sibs.map { it.name })
        val off = L3Filter(emptySet()).hiding(tree, sibs)
        assertTrue(sibs.all(off::hides))
        assertFalse(off.hides(reconfiguration))
        assertFalse(off.hides(L3Kind(L3Group.NR_RRC, "BCCH-DL-SCH", "System Information")))
        assertEquals(Tick.SOME, off.tick(nr.kinds))
        assertFalse(off.showing(tree, sibs).active)
        // A whole channel hidden this way is its wildcard.
        assertEquals(setOf(nrDlDcch.wildcard), L3Filter(emptySet()).hiding(tree, nrDlDcch.kinds).hidden)
        // Shown again from everything hidden: only them.
        assertTrue(L3Filter.NONE.showing(tree, sibs).showsOnly(tree, sibs))
    }

    @Test
    fun aKindOffAndOnAgain() {
        val off = L3Filter(emptySet()).toggle(nr, nrDlDcch, release)
        assertTrue(off.hides(release))
        assertFalse(off.hides(reconfiguration))
        assertEquals(Tick.SOME, off.tick(nrDlDcch.kinds))
        assertEquals(Tick.SOME, off.tick(nr.kinds))
        assertFalse(off.toggle(nr, nrDlDcch, release).active)
    }

    @Test
    fun aChannelOffKeepsKindsSeenLaterOff() {
        val off = L3Filter(emptySet()).toggle(nr, nrDlDcch)
        assertEquals(setOf(nrDlDcch.wildcard), off.hidden)
        assertTrue(off.hides(L3Kind(L3Group.NR_RRC, "DL-DCCH", "Something New")))
        assertEquals(Tick.OFF, off.tick(nrDlDcch.kinds))
        // One kind back on: the channel's others stay off individually.
        val one = off.toggle(nr, nrDlDcch, reconfiguration)
        assertFalse(one.hides(reconfiguration))
        assertTrue(one.hides(release))
        assertEquals(Tick.SOME, one.tick(nrDlDcch.kinds))
        // Partly on → all on.
        assertFalse(one.toggle(nr, nrDlDcch).active)
    }

    @Test
    fun everyKindOffBecomesTheChannelOff() {
        var filter = L3Filter(emptySet())
        for (kind in nrDlDcch.kinds) filter = filter.toggle(nr, nrDlDcch, kind)
        assertEquals(setOf(nrDlDcch.wildcard), filter.hidden)
    }

    @Test
    fun aGroupOffAndAChannelOfItBack() {
        val off = L3Filter(emptySet()).toggle(nr)
        assertEquals(setOf(nr.wildcard), off.hidden)
        assertEquals(Tick.OFF, off.tick(nr.kinds))
        val back = off.toggle(nr, nrDlDcch)
        assertEquals(Tick.ON, back.tick(nrDlDcch.kinds))
        assertEquals(Tick.SOME, back.tick(nr.kinds))
        assertTrue(back.hides(L3Kind(L3Group.NR_RRC, "UL-DCCH", "Measurement Report")))
        // A kind from a fully disabled group: only it comes back.
        val kind = off.toggle(nr, nrDlDcch, release)
        assertFalse(kind.hides(release))
        assertTrue(kind.hides(reconfiguration))
        assertTrue(kind.hides(L3Kind(L3Group.NR_RRC, "PCCH", "Paging")))
        // Every channel off again → the group.
        var all = L3Filter(emptySet())
        for (sub in nr.subs) all = all.toggle(nr, sub)
        assertEquals(setOf(nr.wildcard), all.hidden)
        // Group partly on → all on.
        assertFalse(back.toggle(nr).active)
        assertEquals(setOf(nr.wildcard), L3Filter(emptySet()).toggle(nr).hidden)
    }

    @Test
    fun templatesKeptAndReadBack() {
        val saved = listOf(
            L3FilterTemplate("a", "RRC only", setOf("NAS|*", "IMS|*", "GERAN|*", "UMTS|*")),
            L3FilterTemplate("b", "", setOf(reconfiguration.id, nrDlDcch.wildcard)),
        )
        assertEquals(saved, L3FilterTemplate.read(L3FilterTemplate.write(saved)))
        // Nothing saved, or broken text: no templates; one without an ID is dropped.
        assertEquals(emptyList<L3FilterTemplate>(), L3FilterTemplate.read(null))
        assertEquals(emptyList<L3FilterTemplate>(), L3FilterTemplate.read("{"))
        assertEquals(listOf(saved[0]), L3FilterTemplate.read(L3FilterTemplate.write(saved).replace("\"id\":\"b\"", "\"id\":\"\"")))
    }

    @Test
    fun aTemplateWithoutANameIsCalledByWhatItShows() {
        fun summary(filter: L3Filter) = L3FilterTemplate.summary(filter, tree, { "$it (part)" }, { "All but $it" }, "Nothing shown")
        val nas = tree.first { it.group == L3Group.NAS }
        val lte = tree.first { it.group == L3Group.LTE_RRC }
        // Fewer groups off than on: list the ones off.
        assertEquals("All but NAS", summary(L3Filter(emptySet()).toggle(nas)))
        assertEquals("All but RRC NR (part)", summary(L3Filter(emptySet()).toggle(nr, nrDlDcch)))
        // Only LTE and NR RRC, NR's partly.
        var rrc = L3Filter(tree.filter { it.group != L3Group.LTE_RRC && it.group != L3Group.NR_RRC }.map { it.wildcard }.toSet())
        assertEquals("RRC EUTRA, RRC NR", summary(rrc))
        rrc = rrc.toggle(nr, nrDlDcch)
        assertEquals("RRC EUTRA, RRC NR (part)", summary(rrc))
        assertEquals("Nothing shown", summary(L3Filter(tree.map { it.wildcard }.toSet())))
        assertEquals("RRC EUTRA", summary(L3Filter(tree.filter { it !== lte }.map { it.wildcard }.toSet())))
    }
}
