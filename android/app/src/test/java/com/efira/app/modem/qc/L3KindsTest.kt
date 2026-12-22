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
    fun searchKnowsShortAndFullNames() {
        fun finds(query: String, message: L3Message) = L3Kinds.matches(message, L3Kinds.words(query))
        val lteMib = message(L3Layer.LTE_RRC, "Master Information Block", "BCCH-BCH")
        val lteSib1 = message(L3Layer.LTE_RRC, "System Information Block Type 1", "BCCH-DL-SCH")
        val nrMib = message(L3Layer.NR_RRC, "MIB", "BCCH-BCH")
        val nrSib1 = message(L3Layer.NR_RRC, "SIB1", "BCCH-DL-SCH")
        val umtsSib5 = message(L3Layer.UMTS_RRC, "SysInfoType 5", "BCCH-BCH")
        for (mib in listOf(lteMib, nrMib, message(L3Layer.UMTS_RRC, "MIB", "BCCH-BCH"))) {
            assertTrue(finds("MIB", mib))
            assertTrue(finds("master information", mib))
            assertFalse(finds("sib", mib))
        }
        for (sib1 in listOf(lteSib1, nrSib1)) {
            assertTrue(finds("sib1", sib1))
            assertTrue(finds("SIB", sib1))
            assertTrue(finds("system information block type 1", sib1))
            assertFalse(finds("sib2", sib1))
            assertFalse(finds("mib", sib1))
        }
        assertTrue(finds("lte sib1", lteSib1))
        assertFalse(finds("lte sib1", nrSib1))
        assertTrue(finds("sib5", umtsSib5))
        assertTrue(finds("system information block type 5", umtsSib5))
        assertTrue(finds("sib1-nb", message(L3Layer.LTE_RRC, "System Information Block Type 1-NB", "BCCH-DL-SCH-NB")))
        assertTrue(finds("si2quater", message(L3Layer.GSM_RR, "System Information Type 2quater", "BCCH")))
        // A block's number is whole; without one every block is found.
        val umtsSib11 = message(L3Layer.UMTS_RRC, "SysInfoType 11bis", "BCCH-BCH")
        assertFalse(finds("sib1", umtsSib11))
        assertTrue(finds("sib11", umtsSib11))
        assertTrue(finds("sib", umtsSib11))
        val lteSi = message(L3Layer.LTE_RRC, "System Information", "BCCH-DL-SCH", detail = "sib13-v920,sib3")
        assertFalse(finds("sib1", lteSi))
        assertTrue(finds("sib13 sib3", lteSi))
        // Carried by another message, too.
        assertTrue(finds("tau", message(L3Layer.LTE_RRC, "UL Information Transfer", "UL-DCCH").with("Tracking Area Update Request", null, emptyList(), emptyList())))
        assertTrue(finds("dl nas", message(L3Layer.LTE_EMM, "Downlink NAS Transport")))
        assertFalse(finds("tau", message(L3Layer.LTE_EMM, "Attach Request")))
        assertEquals("", L3Kinds.otherNames("RRC Reconfiguration"))
    }

    @Test
    fun searchKnowsNamesWrittenTogether() {
        fun finds(query: String, message: L3Message) = L3Kinds.matches(message, L3Kinds.words(query))
        val nr = message(L3Layer.NR_RRC, "RRC Reconfiguration", "DL-DCCH")
        val lte = message(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", "DL-DCCH")
        val smc = message(L3Layer.NR_RRC, "Security Mode Command", "DL-DCCH")
        assertTrue(finds("RRCReconfiguration", nr))
        assertTrue(finds("rrc-reconfiguration", nr))
        assertFalse(finds("RRCReconfiguration", lte))
        assertTrue(finds("rrcConnectionReconfiguration", lte))
        assertTrue(finds("nr securityModeCommand", smc))
        // From any word on, and while still typed.
        assertTrue(finds("modecommand", smc))
        assertTrue(finds("uecap", message(L3Layer.LTE_RRC, "UE Capability Information", "UL-DCCH")))
        assertFalse(finds("econfigurationc", lte))
        // The full name of a block, its number whole.
        assertTrue(finds("SystemInformationBlockType1", message(L3Layer.NR_RRC, "SIB1", "BCCH-DL-SCH")))
        assertTrue(finds("SystemInformationBlockType1", message(L3Layer.LTE_RRC, "System Information Block Type 1", "BCCH-DL-SCH")))
        assertFalse(finds("SystemInformationBlockType1", message(L3Layer.UMTS_RRC, "SysInfoType 11", "BCCH-BCH")))
        // Too short to join words.
        assertFalse(finds("sms", message(L3Layer.GSM_SM, "SM Status")))
        // Carried by another message.
        assertTrue(finds("pdusessionestablishment", message(L3Layer.NR_MM, "UL NAS Transport").with("PDU Session Establishment Request", null, emptyList(), emptyList())))
        assertTrue(finds("5gmm", message(L3Layer.NR_MM, "Service Request")))
        assertTrue(finds("5gsm", message(L3Layer.NR_SM, "PDU Session Establishment Request")))
        assertFalse(finds("5gmm", message(L3Layer.LTE_EMM, "Service Request")))
        assertEquals(L3Kinds.find(tree, L3Kinds.words("mm5g")), L3Kinds.find(tree, L3Kinds.words("5gmm")))
        assertEquals(listOf("RRC Reconfiguration", "RRC Reconfiguration (PDU)", "RRC Reconfiguration Complete", "RRC Reconfiguration Complete (PDU)"),
            L3Kinds.find(tree, L3Kinds.words("rrcreconfiguration")).filter { it.group == L3Group.NR_RRC }.map { it.name }.sorted())
    }

    @Test
    fun searchKnowsTheCell() {
        fun of(layer: L3Layer, pci: Int?, arfcn: Int?) = L3Message(++number, 1_000, 1, layer, null, "DL-DCCH", "RRC Setup", null, pci, arfcn, ByteArray(0))
        fun finds(query: String, message: L3Message, facts: String? = null) = L3Kinds.matches(message, L3Kinds.words(query), facts)
        val lte = of(L3Layer.LTE_RRC, 245, 1300)
        for (query in listOf("245", "PCI 245", "pci245", "pci:245", "pci: 245", "1300", "earfcn 1300", "arfcn 1300", "setup pci 245 lte", "pci", "earfcn")) assertTrue(query, finds(query, lte))
        for (query in listOf("pci 24", "pci 1300", "earfcn 130", "psc 245")) assertFalse(query, finds(query, lte))
        assertTrue(finds("psc 12", of(L3Layer.UMTS_RRC, 12, 10_687)))
        assertTrue(finds("uarfcn 10687 pci 12", of(L3Layer.UMTS_RRC, 12, 10_687)))
        // A cell the message names, not the level beside it.
        assertTrue(finds("pci 81", lte, "Handover → B7 · PCI 81"))
        assertFalse(finds("pci 90", lte, "Strongest cells: B3 · PCI 81 −90 dBm"))
        assertFalse(finds("pci", of(L3Layer.LTE_EMM, null, null)))
    }

    @Test
    fun kindsFoundByShortNames() {
        fun found(query: String) = L3Kinds.find(tree, L3Kinds.words(query)).map { "${it.group.title}|${it.name}" }
        assertEquals(listOf("RRC UMTS|MIB", "RRC EUTRA|Master Information Block", "RRC EUTRA|Master Information Block-NB", "RRC NR|MIB"), found("mib").take(4))
        assertEquals(listOf("RRC EUTRA|SIB1-BR", "RRC EUTRA|System Information Block Type 1", "RRC EUTRA|System Information Block Type 1-NB"), found("lte sib1").sorted())
        assertEquals(
            listOf("RRC UMTS|SysInfoType 1", "RRC EUTRA|System Information Block Type 1", "RRC EUTRA|SIB1-BR", "RRC EUTRA|System Information Block Type 1-NB", "RRC NR|SIB1"),
            found("sib1"),
        )
        assertEquals(listOf("NAS|Security Mode Command", "NAS|Security Mode Command", "RRC UMTS|Security Mode Command", "RRC EUTRA|Security Mode Command", "RRC EUTRA|Security Mode Command-NB", "RRC NR|Security Mode Command"), found("smc"))
        assertEquals(L3.LTE_EMM.values.filter { it.startsWith("Tracking Area Update") }.map { "NAS|$it" }.toSet(), found("tau").toSet())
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
