package com.music.bitchord

import com.music.bitchord.ui.components.SUPPORTED_LANGUAGES
import com.music.bitchord.ui.components.languageDisplayNameRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationTest {

    @Test
    fun supportedLanguages_containsVietnamese() {
        val viLanguage = SUPPORTED_LANGUAGES.firstOrNull { it.tag == "vi" }
        assertNotNull("Vietnamese language must be in SUPPORTED_LANGUAGES", viLanguage)
        assertEquals(R.string.vietnamese, viLanguage?.nameRes)
        assertEquals(R.string.vietnamese, languageDisplayNameRes("vi"))
    }

    @Test
    fun supportedLanguages_containsPersian() {
        val faLanguage = SUPPORTED_LANGUAGES.firstOrNull { it.tag == "fa" }
        assertNotNull("Persian language must be in SUPPORTED_LANGUAGES", faLanguage)
        assertEquals(R.string.persian, faLanguage?.nameRes)
        assertEquals(R.string.persian, languageDisplayNameRes("fa"))
    }

    @Test
    fun localesConfig_matchesSupportedLanguages() {
        val localesConfigFile = File(resourceDirectory(), "xml/locales_config.xml")
        assertTrue("locales_config.xml must exist", localesConfigFile.exists())

        val factory = DocumentBuilderFactory.newInstance()
        val builder = factory.newDocumentBuilder()
        val doc = builder.parse(localesConfigFile)
        val localeNodes = doc.getElementsByTagName("locale")

        val configuredLocales = mutableListOf<String>()
        for (i in 0 until localeNodes.length) {
            val node = localeNodes.item(i)
            val name = node.attributes.getNamedItem("android:name")?.nodeValue
            if (name != null) configuredLocales.add(name)
        }

        assertTrue("locales_config.xml must include 'vi'", configuredLocales.contains("vi"))
        assertTrue("locales_config.xml must include 'fa'", configuredLocales.contains("fa"))

        for (lang in SUPPORTED_LANGUAGES) {
            assertTrue(
                "locales_config.xml must include '${lang.tag}'",
                configuredLocales.contains(lang.tag),
            )
        }
    }

    @Test
    fun downloadAndPlaylistLabelsHaveMatchingLocaleResources() {
        val resourceDir = resourceDirectory()
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val english = builder.parse(File(resourceDir, "values/strings.xml"))
        val korean = builder.parse(File(resourceDir, "values-ko/strings.xml"))
        val strings = listOf(
            "download_channel_name",
            "download_channel_description",
            "download_notification_title",
            "download_notification_starting",
            "download_notification_queued",
            "download_notification_waiting",
            "download_recovery_channel_name",
            "download_recovery_channel_description",
            "download_recovery_title",
            "download_recovery_progress",
            "playlist_privacy_private",
            "playlist_privacy_unlisted",
            "playlist_privacy_public",
            "sign_in_discord",
        )
        val localeFiles = resourceDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values-") }
            .map { File(it, "strings.xml") }
            .filter { it.isFile }
        for (file in localeFiles) {
            val translated = builder.parse(file)
            for (name in strings) {
                assertMatchingTranslation(
                    "${file.parentFile.name}/$name",
                    english.resource("string", name),
                    translated.resource("string", name),
                )
            }
        }
        for (name in listOf("downloading_song_count", "song_count_plural")) {
            val source = english.resource("plurals", name).getElementsByTagName("item")
            val translation = korean.resource("plurals", name).getElementsByTagName("item")
            for (quantity in listOf("one", "other")) {
                assertMatchingTranslation(
                    "$name ($quantity)",
                    source.withAttribute("quantity", quantity),
                    translation.withAttribute("quantity", quantity),
                )
            }
        }
    }

    private fun assertMatchingTranslation(name: String, source: Element, translation: Element) {
        val placeholders = Regex("""%\d+\$[ds]""")
        assertTrue("$name must have a translation", translation.textContent.isNotBlank())
        assertEquals(
            "$name placeholders",
            placeholders.findAll(source.textContent).map { it.value }.sorted().toList(),
            placeholders.findAll(translation.textContent).map { it.value }.sorted().toList(),
        )
    }

    private fun Document.resource(tag: String, name: String): Element =
        getElementsByTagName(tag).withAttribute("name", name)

    private fun NodeList.withAttribute(attribute: String, value: String): Element =
        (0 until length).asSequence().map { item(it) as Element }
            .single { it.getAttribute(attribute) == value }

    private fun resourceDirectory(): File {
        val projectRoot = File(".").canonicalFile
        val fromRoot = File(projectRoot, "app/src/main/res")
        return if (fromRoot.isDirectory) fromRoot else File(projectRoot, "src/main/res")
    }
}
