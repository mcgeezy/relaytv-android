package pro.relaytv

internal enum class FallbackPillState {
    HIDDEN,
    LEGACY_CONNECTED,
    OFFLINE,
}

internal data class ThemeSyncState(
    val isLight: Boolean,
    val backgroundColor: Int,
)

internal object WebBridgePolicy {
    const val DEFAULT_DARK_BG: Int = 0xFF05070D.toInt()
    const val DEFAULT_LIGHT_BG: Int = 0xFFEDF2FF.toInt()
    const val LEGACY_FALLBACK_DELAY_MS: Long = 900L

    private val BCP47_TAG_RE = Regex("^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*$")
    private val LEGACY_LANG_ALIASES = mapOf(
        "iw" to "he",
        "in" to "id",
        "ji" to "yi",
    )

    fun normalizeLanguageTag(rawTag: String?): String? {
        val cleaned = rawTag?.trim()?.replace('_', '-') ?: return null
        if (cleaned.isEmpty() || !BCP47_TAG_RE.matches(cleaned)) return null
        val parts = cleaned.split('-')
        val rawLang = parts.first().lowercase()
        if (rawLang == "und") return null
        val lang = LEGACY_LANG_ALIASES[rawLang] ?: rawLang
        val normalized = buildList {
            add(lang)
            for (index in 1 until parts.size) {
                val sub = parts[index]
                when {
                    sub.length == 4 && sub.all { it.isLetter() } ->
                        add(sub.first().uppercaseChar() + sub.substring(1).lowercase())
                    (sub.length == 2 && sub.all { it.isLetter() }) ||
                        (sub.length == 3 && sub.all { it.isDigit() }) ->
                        add(sub.uppercase())
                    else -> add(sub.lowercase())
                }
            }
        }
        return normalized.joinToString("-")
    }

    /**
     * Builds an RFC 9110 `Accept-Language` header reflecting the app's active locale list
     * (including Android 13+ per-app language selection) without overriding an explicit
     * `relaytv_lang` cookie or `localStorage` preference inside `/ui`.
     */
    fun buildAcceptLanguageHeader(languageTags: Iterable<String>): String? {
        val ordered = mutableListOf<String>()
        val seenLower = mutableSetOf<String>()

        fun addCandidate(tag: String) {
            if (ordered.size >= 10) return
            val key = tag.lowercase()
            if (seenLower.add(key)) {
                ordered.add(tag)
            }
        }

        for (raw in languageTags) {
            val normalized = normalizeLanguageTag(raw) ?: continue
            addCandidate(normalized)
            val baseLang = normalized.substringBefore('-')
            if (baseLang != normalized) {
                addCandidate(baseLang)
            }
        }

        if (ordered.isEmpty()) return null
        return ordered.mapIndexed { index, tag ->
            if (index == 0) {
                tag
            } else {
                val qTenths = (10 - index).coerceAtLeast(1)
                "$tag;q=0.$qTenths"
            }
        }.joinToString(",")
    }

    fun isTrustedBridgeOrigin(activeBaseUrl: String?, currentPageUrl: String?): Boolean {
        if (activeBaseUrl.isNullOrBlank() || currentPageUrl.isNullOrBlank()) {
            return false
        }
        return HostStore.isSameServerUrl(activeBaseUrl, currentPageUrl)
    }

    fun parseHexColor(hex: String?): Int? {
        val raw = hex?.trim() ?: return null
        if (!raw.startsWith("#")) return null
        val digits = raw.substring(1)
        return when (digits.length) {
            6 -> {
                val rgb = digits.toLongOrNull(16) ?: return null
                (0xFF000000L or rgb).toInt()
            }
            8 -> {
                val argb = digits.toLongOrNull(16) ?: return null
                argb.toInt()
            }
            else -> null
        }
    }

    fun resolveThemeSync(effectiveTheme: String?, bgColorHex: String?): ThemeSyncState {
        val isLight = effectiveTheme?.trim()?.equals("light", ignoreCase = true) == true
        val fallbackColor = if (isLight) DEFAULT_LIGHT_BG else DEFAULT_DARK_BG
        val resolvedColor = parseHexColor(bgColorHex) ?: fallbackColor
        return ThemeSyncState(
            isLight = isLight,
            backgroundColor = resolvedColor,
        )
    }

    fun resolveFallbackPillState(
        bridgeReady: Boolean,
        isOffline: Boolean,
        legacyGraceElapsed: Boolean,
    ): FallbackPillState {
        return when {
            isOffline -> FallbackPillState.OFFLINE
            bridgeReady -> FallbackPillState.HIDDEN
            legacyGraceElapsed -> FallbackPillState.LEGACY_CONNECTED
            else -> FallbackPillState.HIDDEN
        }
    }
}
