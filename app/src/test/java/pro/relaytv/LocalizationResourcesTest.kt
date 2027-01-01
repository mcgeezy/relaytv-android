package pro.relaytv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationResourcesTest {

    private data class StringEntry(
        val name: String,
        val rawValue: String,
        val translatable: Boolean,
    )

    private data class PlaceholderSpec(
        val position: Int,
        val conversion: Char,
    )

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private val UNESCAPED_APOSTROPHE_RE = Regex("""(?<!\\)'""")
        private val UNESCAPED_QUOTE_RE = Regex("""(?<!\\)"""")
        private val PRINTF_TOKEN_RE = Regex("""%(?:(\d+)\$)?[-+# 0,(]*\d*(?:\.\d+)?([%a-zA-Z])""")
        private val BARE_PERCENT_RE = Regex("""%(?!(?:\d+\$)?[-+# 0,(]*\d*(?:\.\d+)?[%a-zA-Z])""")

        private val EXPECTED_LOCALE_CONFIG = listOf(
            "en",
            "es",
            "de",
            "fr",
            "pt-BR",
            "ja",
            "pl",
            "ar",
            "he",
        )

        private val EXPECTED_VALUES_DIRS = setOf(
            "values-es",
            "values-de",
            "values-fr",
            "values-pt-rBR",
            "values-pt",
            "values-ja",
            "values-pl",
            "values-ar",
            "values-iw",
            "values-b+he",
        )

        private val REQUIRED_MEDIA_TOKENS = listOf(
            "RelayTV",
            "MP3",
            "M4A",
            "AAC",
            "WAV",
            "FLAC",
            "OGG",
            "OPUS",
            "MP4",
            "WebM",
        )
    }

    private fun resolveMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
        )
        return candidates.firstOrNull { File(it, "AndroidManifest.xml").isFile }
            ?: error("Unable to locate app/src/main from working directory ${File(".").absolutePath}")
    }

    private fun parseXml(file: File): Element {
        assertTrue("Expected XML file to exist: ${file.path}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
        }
        val doc = factory.newDocumentBuilder().parse(file)
        doc.documentElement.normalize()
        return doc.documentElement
    }

    private fun parseStringsXml(file: File): List<StringEntry> {
        val root = parseXml(file)
        assertEquals("Root element in ${file.path} must be <resources>", "resources", root.tagName)

        val seenNames = mutableSetOf<String>()
        val entries = mutableListOf<StringEntry>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val el = node as Element
            assertEquals("Unexpected tag <${el.tagName}> in ${file.path}", "string", el.tagName)

            val name = el.getAttribute("name").trim()
            assertTrue("Blank string resource name in ${file.path}", name.isNotEmpty())
            assertTrue("Duplicate string key '$name' in ${file.path}", seenNames.add(name))

            val translatableAttr = el.getAttribute("translatable").trim()
            val translatable = !translatableAttr.equals("false", ignoreCase = true)
            val rawText = el.textContent ?: ""
            entries.add(
                StringEntry(
                    name = name,
                    rawValue = rawText,
                    translatable = translatable,
                )
            )
        }
        return entries
    }

    private fun extractPlaceholders(fileLabel: String, key: String, rawValue: String): List<PlaceholderSpec> {
        assertFalse(
            "Invalid or unescaped '%' sequence in $fileLabel:$key -> $rawValue",
            BARE_PERCENT_RE.containsMatchIn(rawValue),
        )
        var implicitIndex = 0
        val specs = mutableListOf<PlaceholderSpec>()
        for (match in PRINTF_TOKEN_RE.findAll(rawValue)) {
            val conv = match.groupValues[2].single()
            if (conv == '%') continue
            val explicitPos = match.groupValues[1].takeIf { it.isNotEmpty() }?.toInt()
            val pos = if (explicitPos != null) {
                explicitPos
            } else {
                implicitIndex += 1
                implicitIndex
            }
            specs.add(PlaceholderSpec(position = pos, conversion = conv.lowercaseChar()))
        }
        return specs.sortedWith(compareBy({ it.position }, { it.conversion }))
    }

    private fun unescapeAndroidString(rawValue: String): String =
        rawValue
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace("\\n", "\n")

    @Test
    fun baseAndLocalizedStringsHaveCompleteParityPlaceholdersAndEscaping() {
        val mainDir = resolveMainDir()
        val resDir = File(mainDir, "res")
        val baseFile = File(resDir, "values/strings.xml")
        val baseEntries = parseStringsXml(baseFile)

        val translatableBase = baseEntries.filter { it.translatable }.associateBy { it.name }
        val nonTranslatableKeys = baseEntries.filterNot { it.translatable }.map { it.name }.toSet()

        assertTrue(
            "Expected app_name and privacy_policy_url to be marked translatable=\"false\"",
            nonTranslatableKeys.containsAll(listOf("app_name", "privacy_policy_url")),
        )
        assertTrue("Expected at least 50 translatable strings", translatableBase.size >= 50)

        for (entry in baseEntries) {
            assertTrue("Blank string value in values/strings.xml:${entry.name}", entry.rawValue.isNotBlank())
            assertFalse(
                "Unescaped bare apostrophe in values/strings.xml:${entry.name} -> ${entry.rawValue}",
                UNESCAPED_APOSTROPHE_RE.containsMatchIn(entry.rawValue),
            )
            assertFalse(
                "Unescaped bare quote in values/strings.xml:${entry.name} -> ${entry.rawValue}",
                UNESCAPED_QUOTE_RE.containsMatchIn(entry.rawValue),
            )
        }

        val basePlaceholders = translatableBase.mapValues { (key, entry) ->
            extractPlaceholders("values/strings.xml", key, entry.rawValue)
        }

        val localizedDirs = resDir.listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values-") && File(it, "strings.xml").isFile }
            .sortedBy { it.name }

        assertEquals(
            "Expected exact set of localized values-* directories",
            EXPECTED_VALUES_DIRS,
            localizedDirs.map { it.name }.toSet(),
        )

        val parsedByDir = mutableMapOf<String, Map<String, String>>()

        for (dir in localizedDirs) {
            val file = File(dir, "strings.xml")
            val label = "${dir.name}/strings.xml"
            val entries = parseStringsXml(file)

            assertTrue(
                "$label should not redeclare translatable=\"false\" entries",
                entries.all { it.translatable },
            )

            val localizedMap = entries.associate { it.name to it.rawValue }
            parsedByDir[dir.name] = localizedMap

            val forbiddenPresent = localizedMap.keys.intersect(nonTranslatableKeys)
            assertEquals(
                "$label must not contain non-translatable keys",
                emptySet<String>(),
                forbiddenPresent,
            )

            val missingKeys = translatableBase.keys - localizedMap.keys
            val extraKeys = localizedMap.keys - translatableBase.keys
            assertEquals("Missing keys in $label", emptySet<String>(), missingKeys)
            assertEquals("Extra unknown keys in $label", emptySet<String>(), extraKeys)

            for ((key, rawValue) in localizedMap) {
                assertTrue("Blank translation in $label:$key", rawValue.isNotBlank())
                assertFalse(
                    "Unescaped bare apostrophe in $label:$key -> $rawValue",
                    UNESCAPED_APOSTROPHE_RE.containsMatchIn(rawValue),
                )
                assertFalse(
                    "Unescaped bare quote in $label:$key -> $rawValue",
                    UNESCAPED_QUOTE_RE.containsMatchIn(rawValue),
                )

                val expectedSpecs = basePlaceholders.getValue(key)
                val actualSpecs = extractPlaceholders(label, key, rawValue)
                assertEquals(
                    "Printf placeholder mismatch in $label:$key",
                    expectedSpecs,
                    actualSpecs,
                )

                if (actualSpecs.isNotEmpty()) {
                    val sampleArgs = actualSpecs.map { spec ->
                        when (spec.conversion) {
                            'd' -> 42
                            else -> "Living Room"
                        }
                    }.toTypedArray()
                    val formatted = String.format(Locale.ROOT, unescapeAndroidString(rawValue), *sampleArgs)
                    assertTrue("Formatted string should not be blank in $label:$key", formatted.isNotBlank())
                }
            }

            val unsupportedMsg = localizedMap.getValue("share_media_unsupported")
            for (token in REQUIRED_MEDIA_TOKENS) {
                assertTrue(
                    "Expected '$token' to remain preserved in $label:share_media_unsupported",
                    unsupportedMsg.contains(token),
                )
            }
        }

        assertEquals(
            "values-iw and values-b+he Hebrew catalogs must stay in sync",
            parsedByDir.getValue("values-iw"),
            parsedByDir.getValue("values-b+he"),
        )
        assertEquals(
            "values-pt-rBR and values-pt Portuguese catalogs must stay in sync",
            parsedByDir.getValue("values-pt-rBR"),
            parsedByDir.getValue("values-pt"),
        )
    }

    @Test
    fun localizedServerCountsCoverEachQuantityAndFormatNumbers() {
        val resDir = File(resolveMainDir(), "res")
        for (dir in EXPECTED_VALUES_DIRS + "values") {
            val quantities = when (dir) {
                "values-ja" -> setOf("other")
                "values-ar" -> setOf("zero", "one", "two", "few", "many", "other")
                "values-iw", "values-b+he" -> setOf("one", "two", "other")
                "values-pl" -> setOf("one", "few", "many", "other")
                "values-fr", "values-es", "values-pt", "values-pt-rBR" -> setOf("one", "many", "other")
                else -> setOf("one", "other")
            }
            val groups = parseXml(File(resDir, "$dir/plurals.xml")).getElementsByTagName("plurals")
            val names = mutableSetOf<String>()
            for (i in 0 until groups.length) {
                val group = groups.item(i) as Element
                val name = group.getAttribute("name")
                if (name !in setOf("discovery_count", "discovery_add")) continue
                names.add(name)
                val items = group.getElementsByTagName("item")
                val seen = mutableSetOf<String>()
                for (j in 0 until items.length) {
                    val item = items.item(j) as Element
                    val quantity = item.getAttribute("quantity")
                    val label = "$dir/$name/$quantity"
                    assertTrue(label, seen.add(quantity) && item.textContent.isNotBlank())
                    val specs = extractPlaceholders(dir, name, item.textContent)
                    // Some languages spell out zero, one or two without a numeral.
                    if (quantity in setOf("zero", "one", "two") && specs.isEmpty()) continue
                    assertEquals(label, listOf(PlaceholderSpec(1, 'd')), specs)
                }
                assertEquals("$dir/$name", quantities, seen)
            }
            assertEquals(dir, setOf("discovery_count", "discovery_add"), names)
        }
    }

    @Test
    fun localesConfigAndManifestDeclareAllSupportedLanguagesAndRtl() {
        val mainDir = resolveMainDir()
        val resDir = File(mainDir, "res")
        val localesRoot = parseXml(File(resDir, "xml/locales_config.xml"))
        assertEquals("locale-config", localesRoot.tagName)

        val declaredLocales = mutableListOf<String>()
        val children = localesRoot.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val el = node as Element
            assertEquals("locale", el.tagName)
            val name = el.getAttributeNS(ANDROID_NS, "name").trim()
            assertTrue("Blank locale name in locales_config.xml", name.isNotEmpty())
            declaredLocales.add(name)
        }

        assertEquals(
            "locales_config.xml must list all 9 RelayTV locales in canonical order",
            EXPECTED_LOCALE_CONFIG,
            declaredLocales,
        )

        for (locale in declaredLocales) {
            if (locale == "en") {
                assertTrue(File(resDir, "values/strings.xml").isFile)
                continue
            }
            val expectedDirs = when (locale) {
                "pt-BR" -> listOf("values-pt-rBR", "values-pt")
                "he" -> listOf("values-iw", "values-b+he")
                else -> listOf("values-$locale")
            }
            for (dirName in expectedDirs) {
                assertTrue(
                    "Locale '$locale' in locales_config.xml requires res/$dirName/strings.xml",
                    File(resDir, "$dirName/strings.xml").isFile,
                )
            }
        }

        val manifestRoot = parseXml(File(mainDir, "AndroidManifest.xml"))
        val appNode = manifestRoot.getElementsByTagName("application").item(0) as? Element
        assertNotNull("Expected <application> element in AndroidManifest.xml", appNode)
        assertEquals(
            "@xml/locales_config",
            appNode!!.getAttributeNS(ANDROID_NS, "localeConfig"),
        )
        assertEquals(
            "true",
            appNode.getAttributeNS(ANDROID_NS, "supportsRtl"),
        )
    }
}
