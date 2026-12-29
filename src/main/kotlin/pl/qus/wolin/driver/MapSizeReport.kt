package pl.qus.wolin.driver

/**
 * Parses an `ld.lld` `-Map` file and renders a concise section/headroom/symbol
 * size breakdown for `--size-report` and automatic linker-overflow diagnostics.
 */
enum class BuildMode(val label: String) {
    STANDARD("c64"),
    HIRES("--hires"),
    ALL_RAM("--all-ram"),
    OS("--os"),
    OS_GUI_KERNEL("--os-gui-kernel"),
    OS_GUI_PROC("--os-gui-proc"),
    OS_GUI_PROC_WLIB("--os-gui-proc --wlib"),
    OS_GUI_DRV("--os-gui-drv"),
    OS_GUI_LIB("--os-gui-lib"),
    CUSTOM("--linker-script"),
}

data class SectionSize(
    val name: String,
    val vma: Long,
    val size: Int,
)

data class SymbolSize(
    val name: String,
    val section: String,
    val vma: Long,
    val size: Int,
)

data class SizeSummary(
    val sections: Map<String, SectionSize>,
    val symbols: List<SymbolSize>,
    val assignments: Map<String, Long>,
    val textSize: Int,
    val rodataSize: Int,
    val dataSize: Int,
    val bssSize: Int,
    val noinitSize: Int,
    val reuRodataSize: Int,
    val overlaySizes: Map<Int, Int>,
    val extLen: Int,
    val procLoadEnd: Long?,
    val noinitEnd: Long?,
    val wlibEnd: Long?,
)

object MapSizeReport {

    private val NON_IMAGE_SECTIONS = setOf(
        ".comment", ".llvm_sympart", ".symtab", ".shstrtab", ".strtab",
        ".debug_info", ".debug_abbrev", ".debug_line", ".debug_str", ".debug_ranges",
    )

    private val LINE_RE = Regex("""^\s*([0-9a-fA-F]+)\s+([0-9a-fA-F]+)\s+([0-9a-fA-F]+)\s+([0-9a-fA-F]+)(\s+)(.*)$""")
    private val ASSIGN_RE = Regex("""^([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+)$""")
    private val OVL_RE = Regex("""^\.ovl([0-7])$""")

    fun parse(mapText: String): SizeSummary {
        val sections = LinkedHashMap<String, SectionSize>()
        val symbols = mutableListOf<SymbolSize>()
        val assignments = LinkedHashMap<String, Long>()
        var currentSection: String? = null

        for (rawLine in mapText.lineSequence()) {
            val m = LINE_RE.matchEntire(rawLine) ?: continue
            val vma = m.groupValues[1].toLongOrNull(16) ?: continue
            val size = m.groupValues[3].toLongOrNull(16)?.toInt() ?: continue
            val spacing = m.groupValues[5]
            val rest = m.groupValues[6].trim()
            if (rest.isEmpty()) continue

            val indent = spacing.length
            when {
                // Out column: 1 space after Align
                indent <= 4 -> {
                    val assign = ASSIGN_RE.matchEntire(rest)
                    if (assign != null) {
                        assignments[assign.groupValues[1]] = vma
                    } else if (rest.startsWith(".") && !rest.startsWith(". =")) {
                        currentSection = rest
                        sections[rest] = SectionSize(rest, vma, size)
                    }
                }
                // In column: 9 spaces after Align (input section or linker assignment inside section)
                indent in 5..12 -> {
                    val assign = ASSIGN_RE.matchEntire(rest)
                    if (assign != null) {
                        assignments[assign.groupValues[1]] = vma
                    }
                }
                // Symbol column: 17 spaces after Align
                else -> {
                    val sec = currentSection ?: continue
                    if (sec in NON_IMAGE_SECTIONS) continue
                    if (size <= 0) continue
                    if (rest.contains(" = ") || rest.startsWith("BYTE(") || rest.startsWith("SHORT(")) continue
                    symbols += SymbolSize(name = rest, section = sec, vma = vma, size = size)
                }
            }
        }

        val overlaySizes = LinkedHashMap<Int, Int>()
        for (i in 0..7) {
            val sz = sections[".ovl$i"]?.size ?: 0
            if (sz > 0 || sections.containsKey(".ovl$i")) {
                overlaySizes[i] = sz
            }
        }
        val reuRodataSize = sections[".reu_rodata"]?.size ?: 0
        val extLen = reuRodataSize + overlaySizes.values.sum()

        return SizeSummary(
            sections = sections,
            symbols = symbols,
            assignments = assignments,
            textSize = sections[".text"]?.size ?: 0,
            rodataSize = sections[".rodata"]?.size ?: 0,
            dataSize = sections[".data"]?.size ?: 0,
            bssSize = sections[".bss"]?.size ?: 0,
            noinitSize = sections[".noinit"]?.size ?: 0,
            reuRodataSize = reuRodataSize,
            overlaySizes = overlaySizes,
            extLen = extLen,
            procLoadEnd = assignments["__proc_load_end"],
            noinitEnd = assignments["__noinit_end"],
            wlibEnd = assignments["__wlib_end"],
        )
    }

    fun format(summary: SizeSummary, mode: BuildMode): String {
        val sb = StringBuilder()
        sb.appendLine("=== Wolin Size Report (${mode.label}) ===")

        val headerSections = listOf(".basic_header", ".kernel_syscalls", ".wproc_header", ".wlib_header", ".wmd_header")
        val residentOrder = headerSections + listOf(".text", ".rodata", ".data", ".bss", ".noinit", ".zp.data", ".zp.bss", ".zp")
        sb.appendLine("Sections:")
        for (name in residentOrder) {
            val sec = summary.sections[name] ?: continue
            if (sec.size == 0 && name !in listOf(".text", ".rodata", ".data", ".bss", ".noinit")) continue
            sb.appendLine(
                String.format("  %-16s %6d B (0x%04X) @ \$%04X", name, sec.size, sec.size, sec.vma),
            )
        }

        val activeOverlays = summary.overlaySizes.filterValues { it > 0 }
        val hasOverlays = activeOverlays.isNotEmpty()
        if (summary.reuRodataSize > 0) {
            val vma = summary.sections[".reu_rodata"]?.vma ?: 0xC000L
            sb.appendLine(
                String.format("  %-16s %6d B (0x%04X) @ \$%04X", ".reu_rodata", summary.reuRodataSize, summary.reuRodataSize, vma),
            )
        }
        for ((id, sz) in activeOverlays) {
            val ovlLimit = 4096
            val rem = ovlLimit - sz
            val status = if (rem >= 0) "headroom $rem B" else "OVERFLOW by ${-rem} B (limit $ovlLimit B)"
            sb.appendLine(
                String.format("  %-16s %6d B (0x%04X)  [%s]", ".ovl$id", sz, sz, status),
            )
        }

        sb.appendLine("Limits & Headroom:")
        when (mode) {
            BuildMode.OS_GUI_LIB -> {
                val limit = 8192
                val end = summary.wlibEnd
                val used = if (end != null) {
                    (end - 0xA000L).toInt()
                } else {
                    (summary.sections[".wlib_header"]?.size ?: 0) +
                        summary.textSize + summary.rodataSize + summary.dataSize + summary.bssSize + summary.noinitSize
                }
                sb.appendLine("  wlib image:      ${formatBudget(used, limit, "\$A000-\$BFFF, 8192 B")}")
                if (end != null) sb.appendLine(String.format("  __wlib_end:      \$%04X", end))
            }
            BuildMode.OS_GUI_DRV -> {
                val limit = 768
                val end = summary.noinitEnd
                val used = if (end != null) {
                    (end - 0x5D00L).toInt()
                } else {
                    (summary.sections[".wmd_header"]?.size ?: 0) +
                        summary.textSize + summary.rodataSize + summary.dataSize + summary.bssSize + summary.noinitSize
                }
                sb.appendLine("  driver slot:     ${formatBudget(used, limit, "\$5D00-\$5FFF, 768 B")}")
                if (end != null) sb.appendLine(String.format("  __noinit_end:    \$%04X", end))
            }
            BuildMode.OS_GUI_KERNEL -> {
                val limit = 0x54FF
                val end = summary.noinitEnd
                val used = if (end != null) (end - 0x0801L).toInt() else {
                    summary.textSize + summary.rodataSize + summary.dataSize + summary.bssSize + summary.noinitSize
                }
                sb.appendLine("  kernel RAM:      ${formatBudget(used, limit, "\$0801-\$5CFF")}")
                if (end != null) sb.appendLine(String.format("  __noinit_end:    \$%04X", end))
            }
            BuildMode.OS_GUI_PROC, BuildMode.OS_GUI_PROC_WLIB -> {
                val ramLimit = if (mode == BuildMode.OS_GUI_PROC_WLIB) 0xA000L else 0xC000L
                val ovlWinBase = if (mode == BuildMode.OS_GUI_PROC_WLIB) 0x9000L else 0xB000L
                val residentLimit = if (hasOverlays) ovlWinBase else ramLimit
                val residentLimitHex = String.format("\$%04X", residentLimit)
                val end = summary.noinitEnd ?: summary.procLoadEnd
                if (summary.procLoadEnd != null) {
                    sb.appendLine(String.format("  __proc_load_end: \$%04X (%d B loaded)", summary.procLoadEnd, summary.procLoadEnd - 0x6000L))
                }
                if (end != null) {
                    val used = (end - 0x6000L).toInt()
                    val limitBytes = (residentLimit - 0x6000L).toInt()
                    val tag = if (hasOverlays) "$residentLimitHex overlay window base" else "$residentLimitHex RAM limit"
                    sb.appendLine(
                        String.format("  __noinit_end:    \$%04X  [%s]", end, formatBudget(used, limitBytes, tag)),
                    )
                }
                if (summary.extLen > 0) {
                    val extLimit = 0x3F80
                    sb.appendLine(
                        "  ext_len (REU):   ${formatBudget(summary.extLen, extLimit, "0x3F80 / 16256 B")}",
                    )
                }
            }
            else -> {
                val total = summary.textSize + summary.rodataSize + summary.dataSize + summary.bssSize + summary.noinitSize
                sb.appendLine(String.format("  total resident:  %d B (0x%04X)", total, total))
                if (summary.noinitEnd != null) {
                    sb.appendLine(String.format("  __noinit_end:    \$%04X", summary.noinitEnd))
                }
            }
        }

        val residentSyms = summary.symbols
            .filter { OVL_RE.matchEntire(it.section) == null && it.section != ".reu_rodata" }
            .sortedByDescending { it.size }
            .take(10)
        if (residentSyms.isNotEmpty()) {
            sb.appendLine("Top ${residentSyms.size} resident symbols:")
            for (sym in residentSyms) {
                sb.appendLine(String.format("  %5d B (0x%04X)  %-10s %s", sym.size, sym.size, sym.section, sym.name))
            }
        }

        val overlaySyms = summary.symbols
            .filter { OVL_RE.matchEntire(it.section) != null }
            .sortedByDescending { it.size }
            .take(10)
        if (overlaySyms.isNotEmpty()) {
            sb.appendLine("Top ${overlaySyms.size} overlay symbols:")
            for (sym in overlaySyms) {
                sb.appendLine(String.format("  %5d B (0x%04X)  %-10s %s", sym.size, sym.size, sym.section, sym.name))
            }
        }

        return sb.toString()
    }

    private fun formatBudget(used: Int, limit: Int, limitLabel: String): String {
        val rem = limit - used
        return if (rem >= 0) {
            "$used / $limit B ($limitLabel), headroom $rem B"
        } else {
            "$used / $limit B ($limitLabel), OVERFLOW by ${-rem} B"
        }
    }
}
