package com.echoflow.app

import org.junit.jupiter.api.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class BackupPolicyTest {
    @Test fun `private app files and preferences cannot enter cloud backup or device transfer`() {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val manifest = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val app = manifest.getElementsByTagName("application").item(0)
        val android = "http://schemas.android.com/apk/res/android"
        assertEquals("false", app.attributes.getNamedItemNS(android, "allowBackup").nodeValue)
        assertEquals("false", app.attributes.getNamedItemNS(android, "fullBackupContent").nodeValue)
        assertEquals("@xml/data_extraction_rules", app.attributes.getNamedItemNS(android, "dataExtractionRules")?.nodeValue)
        val rules = factory.newDocumentBuilder().parse(File("src/main/res/xml/data_extraction_rules.xml"))
        val domains = setOf("root", "file", "database", "sharedpref", "external", "device_root", "device_file", "device_database", "device_sharedpref")
        for (channel in listOf("cloud-backup", "device-transfer")) {
            val sections = rules.getElementsByTagName(channel)
            assertEquals(1, sections.length)
            val excludes = sections.item(0).childNodes
            val excluded = (0 until excludes.length).map { excludes.item(it) }.filter { it.nodeName == "exclude" }
            assertTrue(excluded.all { it.attributes.getNamedItem("path").nodeValue == "." })
            assertEquals(domains, excluded.map { it.attributes.getNamedItem("domain").nodeValue }.toSet())
        }
    }
}
