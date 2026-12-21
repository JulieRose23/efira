package com.efira.app.modem.sec

import android.content.Context
import android.util.Base64
import com.efira.app.modem.qc.RootShell
import java.io.File
import java.io.IOException

/**
 * The app's own root module (Magisk, KernelSU) for a Shannon modem's combination files: `efira_uecap` overlays the
 * edited files ([UeCapEdit]) on the read-only vendor ones (`/vendor/firmware/uecapconfig`) from the next boot,
 * as community uecap modules do. Removing it restores the vendor's (or another module's) files.
 * - Another module providing the same file would race with ours, so it is disabled while ours has the file (its file
 *   is what ours started from) and re-enabled when ours gives it up.
 * - [save] with `now` also bind-mounts the file over the vendor's in the global mount namespace (as Magisk does at
 *   boot). If another module's file is bound there, Magisk's mounts are shared and ours covers that module's file
 *   too while bound (in memory only); giving the file up unbinds both. A modem restart alone doesn't read a bound file:
 *   shared_modem_platform passes the modem what it read at its own start (seen on an Exynos 5400). So an immediate
 *   change is noted ([platformStale]) and the modem restart first restarts shared_modem_platform ([restartPlatform]).
 * - Next to each changed file the module keeps its source (`base/`, not mounted). Changes are always computed against
 *   it, so a removed combination can be restored and added ones told from the file's.
 * - Data preferences ([UeCapPrefs]) apply on top of the edits: while any is off, `prefs/` keeps the file without them
 *   (the edits, or just the source) and which are off, and the installed file is that one with them applied. The
 *   editor works on the file without them, so it holds only the edits, and its saves keep the preferences.
 *
 * KernelSU 3 and later mounts module files only through a metamodule; its `meta-overlayfs` takes them from its content
 * image (`/data/adb/metamodule/mnt/<id>`, where its installer copies module files, `vendor` next to `system` as a link
 * to `system/vendor`), not from the module directory. Where that image is mounted, our files are copied there too
 * ([mirror]) and other modules' files are looked up there as well. Without a metamodule nothing is mounted at boot;
 * an immediate bind still works until reboot ([unmounted]). KernelSU-Next and SukiSU mount `/data/adb/modules`
 * themselves, like Magisk. Written from the KernelSU and meta-overlayfs sources, not tested on a KernelSU phone.
 */
class UeCapModule(private val context: Context) {
    /**
     * The module's state: its files, the files bound now, the other modules it disabled (by file). A file saved again
     * while bound is a new inode (written beside, then moved in), so the bind still shows the old one, which mountinfo
     * lists with "//deleted"; it must be unbound before the new one is bound (binding onto it fails with ENOENT).
     */
    class State(val files: List<String>, val live: Set<String>, val disabled: Map<String, List<String>>, val removing: Boolean)

    fun state(): State {
        val out = root(
            """
            ls $FILES 2>/dev/null | sed 's/^/file /'
            [ -e $DIR/remove ] && echo removing
            cat $DIR/$DISABLED 2>/dev/null | sed 's/^/off /'
            grep " $MODULE_PATH/" /proc/1/mountinfo | while read -r a b c root rest; do r=${'$'}{root%//deleted}; echo "live ${'$'}{r##*/}"; done
            """.trimIndent(),
        )
        val disabled = out.filter { it.startsWith("off ") }.mapNotNull { line -> line.removePrefix("off ").split(' ').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            .groupBy({ it.first }, { it.second })
        return State(
            files = out.filter { it.startsWith("file ") }.map { it.removePrefix("file ") }.filter(::safe),
            live = out.filter { it.startsWith("live ") }.map { it.removePrefix("live ") }.toSet(),
            disabled = disabled,
            removing = "removing" in out,
        )
    }

    /** Other enabled modules that provide the file [name]. */
    fun owners(name: String): List<String> {
        require(safe(name))
        return root(
            """
            for m in /data/adb/modules/*; do
              id=${'$'}{m##*/}; [ "${'$'}id" = "$ID" ] && continue
              [ -e "${'$'}m/disable" ] || [ -e "${'$'}m/remove" ] && continue
              { [ -f "${'$'}m/system/vendor/firmware/uecapconfig/$name" ] || [ -f "$CONTENT/${'$'}id/system/vendor/firmware/uecapconfig/$name" ]; } && echo "owner ${'$'}id"
            done
            """.trimIndent(),
        ).filter { it.startsWith("owner ") }.map { it.removePrefix("owner ") }.filter(::safeId)
    }

    /** A file to edit: the source changes are made against ([base]) and the module's changed version, if any. */
    class Loaded(val base: ByteArray, val ours: ByteArray?)

    /**
     * Loads the file to edit. Without a module copy: the file the phone boots with, i.e. another enabled module's if
     * one provides it (right after ours gave the file up, that one isn't mounted yet), else the vendor's. With one:
     * that copy and its source (a file saved before sources were kept is its own base).
     */
    fun load(name: String): Loaded {
        require(safe(name))
        val lines = root(
            """
            if [ -f $PREFS/$name ]; then
              echo "ours ${'$'}(base64 -w0 $PREFS/$name)"
              [ -f $BASE/$name ] && echo "base ${'$'}(base64 -w0 $BASE/$name)"
            elif [ -f $FILES/$name ]; then
              echo "ours ${'$'}(base64 -w0 $FILES/$name)"
              [ -f $BASE/$name ] && echo "base ${'$'}(base64 -w0 $BASE/$name)"
            else
              src=$VENDOR/$name
              for m in /data/adb/modules/*; do
                id=${'$'}{m##*/}; [ "${'$'}id" = "$ID" ] && continue
                [ -e "${'$'}m/disable" ] || [ -e "${'$'}m/remove" ] && continue
                [ -f "${'$'}m/system/vendor/firmware/uecapconfig/$name" ] && src="${'$'}m/system/vendor/firmware/uecapconfig/$name"
                [ -f "$CONTENT/${'$'}id/system/vendor/firmware/uecapconfig/$name" ] && src="$CONTENT/${'$'}id/system/vendor/firmware/uecapconfig/$name"
              done
              echo "base ${'$'}(base64 -w0 "${'$'}src")"
            fi
            """.trimIndent(),
            60_000,
        )
        fun part(prefix: String) = lines.firstOrNull { it.startsWith("$prefix ") }?.removePrefix("$prefix ")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { Base64.decode(it, Base64.DEFAULT) }?.takeIf { it.isNotEmpty() }
        val ours = part("ours")
        val base = part("base")
        return when {
            base != null -> Loaded(base, ours)
            ours != null -> Loaded(ours, null)
            else -> throw IOException("$name could not be read")
        }
    }

    /**
     * The file as the modem gets it or will: the module's own if any (saved for the next boot, maybe not mounted yet),
     * else the vendor's or another module's in its place.
     */
    fun read(name: String): ByteArray {
        require(safe(name))
        val line = root("f=$FILES/$name; [ -f \$f ] || f=$VENDOR/$name; base64 -w0 \$f").joinToString("")
        if (line.isEmpty()) throw IOException("$name could not be read")
        return Base64.decode(line, Base64.DEFAULT)
    }

    /** Other LTE files to take combinations from. */
    fun lteFiles(): List<String> = root("ls $VENDOR").filter { it.startsWith("lte_") && safe(it) }

    /**
     * Installs [bytes] as [name] from the next boot ([now]: immediately too), keeping [base], their source, next to
     * them if none is kept yet, and disables other modules providing the same file. A file is moved into place only
     * once complete (written next to the tree, compared, then moved). Needs a root manager with modules (Magisk,
     * KernelSU).
     */
    fun save(name: String, bytes: ByteArray, base: ByteArray, now: Boolean) {
        require(safe(name))
        // With Data preferences off, the installed file is the edited one without them; the edited one is kept for the
        // editor.
        val off = prefs(name)
        val limits = bandLimits(name)
        if (off.isEmpty() && limits.isEmpty()) {
            write(name, bytes, base, null, now)
        } else {
            write(name, UeCapPrefs.apply(bytes, off, UeCapPrefs.lteFile(name), limits), base, Prefs(bytes, off, limits), now)
        }
    }

    /** The file without the Data preferences, which of them are off, and any per-band NR limits. */
    private class Prefs(
        val file: ByteArray,
        val off: Set<UeCapPrefs.Pref>,
        val bandLimits: List<UeCapPrefs.BandLimit> = emptyList(),
    )

    /**
     * Installs [bytes] as [name] (see [save]); [prefs]: the preferences that are off, per-band limits, and the file
     * without them, kept in `prefs/` (null: none off, and `prefs/` drops the file).
     */
    private fun write(name: String, bytes: ByteArray, base: ByteArray, prefs: Prefs?, now: Boolean) {
        val work = File(context.cacheDir, "uecap_$name").apply { writeBytes(bytes) }
        val origin = File(context.cacheDir, "uecap_base_$name").apply { writeBytes(base) }
        val own = File(context.cacheDir, "uecap_prefs_$name").apply { if (prefs != null) writeBytes(prefs.file) else delete() }
        val keep = if (prefs == null) "rm -f $PREFS/$name $PREFS/$name.off" else listOf(
            "mkdir -p $PREFS || exit 7",
            "cp '${own.absolutePath}' $PREFS/$name.part && cmp -s '${own.absolutePath}' $PREFS/$name.part && mv $PREFS/$name.part $PREFS/$name || exit 7",
            "printf '%s\\n' ${UeCapPrefs.format(prefs.off, prefs.bandLimits).lines().filter { it.matches(KEY) }.joinToString(" ") { "'$it'" }} > $PREFS/$name.off",
            "chmod 700 $PREFS; chmod 600 $PREFS/$name $PREFS/$name.off",
        ).joinToString("\n")
        val owners = owners(name)
        try {
            val result = RootShell.run(
                """
                [ -d /data/adb/modules ] || exit 3
                mkdir -p $FILES $BASE || exit 4
                printf '%s\n' 'id=$ID' 'name=Efira: UE capability files' 'version=1' 'versionCode=1' 'author=Efira' 'description=Combination files changed in the app (Info, CA, Edit). Remove the module to have the vendor ones back.' > $DIR/module.prop
                if [ ! -f $BASE/$name ]; then cp '${origin.absolutePath}' $BASE/$name.part && cmp -s '${origin.absolutePath}' $BASE/$name.part && mv $BASE/$name.part $BASE/$name || exit 6; fi
                cp '${work.absolutePath}' $DIR/$name.part && cmp -s '${work.absolutePath}' $DIR/$name.part && mv $DIR/$name.part $FILES/$name || exit 5
                chmod 755 $DIR $DIR/system $DIR/system/vendor $DIR/system/vendor/firmware $FILES $BASE; chmod 644 $DIR/module.prop $FILES/$name $BASE/$name
                chcon u:object_r:system_file:s0 $DIR $DIR/module.prop $DIR/system $DIR/system/vendor $DIR/system/vendor/firmware $FILES
                chcon u:object_r:vendor_fw_file:s0 $FILES/$name
                rm -f $DIR/remove $DIR/disable
                su -v 2>/dev/null | grep -q KernelSU && ln -sfn system/vendor $DIR/vendor
                ${owners.joinToString("\n") { "touch /data/adb/modules/$it/disable; grep -qx '$name $it' $DIR/$DISABLED 2>/dev/null || echo '$name $it' >> $DIR/$DISABLED" }}
                $keep
                ${if (now) "echo $PLATFORM_NOW > $STAMP" else ""}
                """.trimIndent(),
                30_000,
            ) ?: throw IOException("root did not answer")
            when (result.code) {
                0 -> Unit
                3 -> throw IOException("root modules are not there (/data/adb/modules)")
                else -> throw IOException("the module could not be written (${result.code}) ${result.out.trim()}")
            }
        } finally {
            work.delete()
            origin.delete()
            own.delete()
        }
        mirror(name)
        if (now) {
            // A previously bound file of ours shows the old bytes: unbind it first.
            if (name in state().live) unbind(name)
            bind(name)
        }
    }

    /**
     * Gives [name] up: the vendor's file again (re-enabling the modules disabled for it), immediately where it was
     * bound. With Data preferences off, the edits go but the preferences stay, applied to the source.
     */
    fun remove(name: String) {
        require(safe(name))
        val off = prefs(name)
        val limits = bandLimits(name)
        if (off.isNotEmpty() || limits.isNotEmpty()) {
            val base = load(name).base
            write(name, UeCapPrefs.apply(base, off, UeCapPrefs.lteFile(name), limits), base, Prefs(base, off, limits), name in state().live)
            return
        }
        drop(name)
    }

    /** Removes the module's file [name] and what it keeps for it (see [remove]). */
    private fun drop(name: String) {
        val state = state()
        val others = state.disabled[name].orEmpty().filter(::safeId)
        val keepOthers = state.disabled.filterKeys { it != name }
        val result = RootShell.run(
            """
            rm -f $FILES/$name $BASE/$name $PREFS/$name $PREFS/$name.off
            ${others.joinToString("\n") { "rm -f /data/adb/modules/$it/disable" }}
            ${if (name in state.live) "echo $PLATFORM_NOW > $STAMP" else ""}
            ${if (keepOthers.isEmpty()) "rm -f $DIR/$DISABLED" else "printf '%s\\n' ${keepOthers.flatMap { (file, ids) -> ids.map { "'$file $it'" } }.joinToString(" ")} > $DIR/$DISABLED"}
            [ -z "${'$'}(ls $FILES 2>/dev/null)" ] && touch $DIR/remove
            true
            """.trimIndent(),
            30_000,
        ) ?: throw IOException("root did not answer")
        if (result.code != 0) throw IOException("the module could not be changed ${result.out.trim()}")
        unmirror(name)
        if (name in state.live) unbind(name)
    }

    /**
     * Copies [name] into the KernelSU metamodule's content image too, where one is mounted (see the class):
     * meta-overlayfs mounts only what is there. Runs in the global mount namespace, where the metamodule mounted it.
     */
    private fun mirror(name: String) {
        val out = masterRoot(
            """
            mountpoint -q $CONTENT 2>/dev/null || { echo none; exit 0; }
            mkdir -p $MIRROR_FILES || exit 1
            cp $FILES/$name $MIRROR_FILES/$name.part && cmp -s $FILES/$name $MIRROR_FILES/$name.part && mv $MIRROR_FILES/$name.part $MIRROR_FILES/$name || exit 1
            ln -sfn system/vendor $MIRROR/vendor
            chmod 755 $MIRROR $MIRROR/system $MIRROR/system/vendor $MIRROR/system/vendor/firmware $MIRROR_FILES; chmod 644 $MIRROR_FILES/$name
            chcon u:object_r:system_file:s0 $MIRROR $MIRROR/system $MIRROR/system/vendor $MIRROR/system/vendor/firmware $MIRROR_FILES
            chcon u:object_r:vendor_fw_file:s0 $MIRROR_FILES/$name
            echo mirrored
            """.trimIndent(),
        ) ?: throw IOException("root did not answer")
        if ("none" !in out && "mirrored" !in out) {
            throw IOException("the file could not be put in the metamodule's image: ${out.trim()}")
        }
    }

    /** Removes [name] from the metamodule's content image too, and the module's tree there once empty. */
    private fun unmirror(name: String) {
        masterRoot("mountpoint -q $CONTENT 2>/dev/null || exit 0; rm -f $MIRROR_FILES/$name; [ -z \"${'$'}(ls $MIRROR_FILES 2>/dev/null)\" ] && rm -rf $MIRROR; true")
    }

    /**
     * True if an installed file would not be mounted at the next boot: KernelSU 3 and later (whose ksud knows
     * metamodules) with no metamodule installed. KernelSU-Next and SukiSU mount modules themselves and their ksud has
     * no metamount stage. The root manager is the one whose su answers ("<version>:KernelSU", Magisk's "…:MAGISKSU"): a
     * leftover KernelSU keeps its ksud in /data/adb (seen under Magisk 31.1).
     */
    fun unmounted(): Boolean = "bare" in root(
        "su -v 2>/dev/null | grep -q KernelSU && grep -q metamount.sh /data/adb/ksud 2>/dev/null" +
            " && [ ! -e /data/adb/metamodule ] && echo bare",
    )

    /** True if a root manager's module directory exists (Magisk, KernelSU; [save] needs it). */
    fun modules(): Boolean = "yes" in root("[ -d /data/adb/modules ] && echo yes")

    /** The files the module keeps Data preferences for. */
    fun prefsFiles(): List<String> = root("ls $PREFS 2>/dev/null").filter { safe(it) && it != UeCapMapping.FILE_NAME }

    /** The Data preferences switched off for [name] (empty while the module keeps none). */
    fun prefs(name: String): Set<UeCapPrefs.Pref> {
        require(safe(name))
        return UeCapPrefs.parse(root("cat $PREFS/$name.off 2>/dev/null").joinToString("\n"))
    }

    /** Per-band NR limits stored for [name] (empty while none are set). */
    fun bandLimits(name: String): List<UeCapPrefs.BandLimit> {
        require(safe(name))
        return UeCapPrefs.parseBandLimits(root("cat $PREFS/$name.off 2>/dev/null").joinToString("\n"))
    }

    /** True if `/vendor/firmware/uecapconfig/[name]` exists on this phone. */
    fun hasFile(name: String): Boolean = safe(name) && "yes" in root("[ -f $VENDOR/$name ] && echo yes")

    /** True if `/vendor/firmware/uecapconfig/ap_plmn_mapping.binarypb` exists on this phone. */
    fun hasMappingFile(): Boolean = hasFile(UeCapMapping.FILE_NAME)

    /** Available carrier UE capability profiles matching hardware [variant], `PLATFORM` first then sorted by name. */
    fun profilesForVariant(variant: Long): List<UeCapMapping.Profile> {
        val listing = root("ls -l $VENDOR 2>/dev/null")
        val matching = listing.mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            val name = parts.lastOrNull()?.takeIf(::safe) ?: return@mapNotNull null
            val carrier = UeCapConfig.carrierOf(name) ?: return@mapNotNull null
            if (carrier == "lte" || UeCapConfig.variant(name) != variant) return@mapNotNull null
            val size = parts.getOrNull(4)?.toLongOrNull() ?: 0L
            Triple(carrier, name, size)
        }
        if (matching.isEmpty()) return emptyList()
        val script = matching.joinToString("\n") { (_, name, _) ->
            "echo \"$name \$(head -c 24 $VENDOR/$name | od -An -tx1 -v | tr -d ' \\n')\""
        }
        val ids = root(script, timeoutMs = 30_000).mapNotNull { line ->
            val space = line.indexOf(' ')
            if (space <= 0) return@mapNotNull null
            val name = line.substring(0, space)
            val hex = line.substring(space + 1).trim()
            if (hex.length < 2 || hex.length % 2 != 0) return@mapNotNull null
            val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            UeCapConfig.header(bytes)?.id?.let { name to it.toInt() }
        }.toMap()
        return matching.mapNotNull { (carrier, name, size) ->
            val id = ids[name] ?: return@mapNotNull null
            UeCapMapping.Profile(carrier, id, name, size)
        }.distinctBy { it.name }.sortedWith(compareBy({ it.name != "PLATFORM" }, { it.name }))
    }

    /**
     * Applies Data preferences [off] and per-band NR limits [bandLimits] to [name] (empty: back to the edited file, or
     * to the source if there are no edits). Installed from the next boot and, with [now], immediately; the modem takes
     * it at its next restart ([platformStale]).
     */
    fun setPrefs(
        name: String,
        off: Set<UeCapPrefs.Pref>,
        bandLimits: List<UeCapPrefs.BandLimit> = emptyList(),
        now: Boolean = true,
    ) {
        require(safe(name))
        val activeLimits = if (UeCapPrefs.lteFile(name)) emptyList() else bandLimits.filter { it.active }
        val loaded = load(name)
        val own = loaded.ours ?: loaded.base
        when {
            off.isNotEmpty() || activeLimits.isNotEmpty() ->
                write(name, UeCapPrefs.apply(own, off, UeCapPrefs.lteFile(name), activeLimits), loaded.base, Prefs(own, off, activeLimits), now)
            loaded.ours == null || loaded.ours.contentEquals(loaded.base) -> if (name in state().files) drop(name)
            else -> write(name, own, loaded.base, null, now)
        }
    }

    /**
     * True if a file was installed or removed immediately while the current shared_modem_platform was already running:
     * until it restarts, the modem keeps getting the old files. The change records that process in the stamp
     * ([PLATFORM_NOW]); stale while it is the same process. A timestamp won't do: /proc/<pid>'s time is when the kernel
     * created the entry, which is redone after a cache drop, and shared_modem_platform logs a
     * request (`uecap_log_file`) only when the modem asks for the EN-DC / NR CA file (with no SIM on NR the modem took
     * a new LTE file without one).
     */
    fun platformStale(): Boolean = "stale" in root(
        """
        [ -f $STAMP ] || exit 0
        n=$PLATFORM_NOW
        if [ -z "${'$'}n" ] || [ "${'$'}(cat $STAMP)" = "${'$'}n" ]; then echo stale; fi
        """.trimIndent(),
    )

    /**
     * Restarts shared_modem_platform (init's own restart, as after a modem crash) and waits until it runs; it re-reads
     * the files and passes them to the modem at its next start. The service is the one init starts with that command
     * line (e.g. `init.shared_modem_platform`).
     */
    fun restartPlatform() {
        val out = root(
            """
            s=${'$'}(grep -h '^service [^ ]* /vendor/bin/shared_modem_platform -s' /vendor/etc/init/*.rc 2>/dev/null | head -1 | awk '{print ${'$'}2}')
            [ -n "${'$'}s" ] || { echo none; exit 0; }
            old=${'$'}(pidof shared_modem_platform)
            setprop ctl.restart "${'$'}s" || exit 0
            i=0
            while [ ${'$'}i -lt 20 ]; do
              now=${'$'}(pidof shared_modem_platform)
              if [ "${'$'}(getprop init.svc.${'$'}s)" = running ] && [ -n "${'$'}now" ] && [ "${'$'}now" != "${'$'}old" ]; then echo "started ${'$'}s"; break; fi
              sleep 0.5; i=${'$'}((i+1))
            done
            """.trimIndent(),
        )
        if (out.none { it.startsWith("started ") }) throw IOException("shared_modem_platform did not start again (${out.joinToString(" ").ifEmpty { "no answer" }})")
    }

    private fun bind(name: String) {
        val result = masterRoot("mount -o bind,ro $FILES/$name $VENDOR/$name && echo bound") ?: throw IOException("root did not answer")
        if ("bound" !in result) throw IOException("the file could not be put in place now: ${result.trim()}")
    }

    private fun unbind(name: String) {
        masterRoot("umount $VENDOR/$name")
    }

    /**
     * Runs [command] in the global mount namespace (su --mount-master, Magisk and KernelSU), where /vendor is what the
     * system sees.
     */
    private fun masterRoot(command: String): String? = try {
        val process = ProcessBuilder("su", "-mm", "-c", command).redirectErrorStream(true).start()
        process.outputStream.close()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor()
        out
    } catch (_: IOException) {
        null
    }

    private fun root(script: String, timeoutMs: Long = 30_000): List<String> =
        (RootShell.run(script, timeoutMs) ?: throw IOException("root did not answer")).out.lines().map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        const val ID = "efira_uecap"
        private const val DIR = "/data/adb/modules/$ID"
        private const val FILES = "$DIR/system/vendor/firmware/uecapconfig"
        private const val BASE = "$DIR/base"
        private const val MODULE_PATH = "/adb/modules/$ID"
        private const val VENDOR = "/vendor/firmware/uecapconfig"

        /** KernelSU meta-overlayfs content image that module files are mounted from (see the class). */
        private const val CONTENT = "/data/adb/metamodule/mnt"
        private const val MIRROR = "$CONTENT/$ID"
        private const val MIRROR_FILES = "$MIRROR/system/vendor/firmware/uecapconfig"
        private const val DISABLED = "efira_disabled"
        /** The shared_modem_platform running when a file was changed immediately (see [platformStale]). */
        private const val STAMP = "$DIR/changed"

        /**
         * The running shared_modem_platform as "<pid> <start>" (start in clock ticks since boot, field 22 of
         * /proc/<pid>/stat), empty if none. It identifies the process, so no clock or kernel cache can blur it.
         */
        private const val PLATFORM_NOW =
            "\$(p=\$(pidof shared_modem_platform | cut -d' ' -f1); [ -n \"\$p\" ] && echo \"\$p \$(sed 's/.*) //' /proc/\$p/stat | cut -d' ' -f20)\")"
        private const val PREFS = "$DIR/prefs"
        private val KEY = Regex("[a-z0-9_:]+")

        private val NAME = Regex("""[A-Za-z0-9_]+\.binarypb""")
        private val MODULE = Regex("""[A-Za-z0-9._-]+""")

        fun safe(name: String) = NAME.matches(name)
        private fun safeId(id: String) = MODULE.matches(id)
    }
}
