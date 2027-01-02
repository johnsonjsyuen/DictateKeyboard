/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.advanced

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies the fork's backup XML invariants:
 * - `prompts.db` is backed up across all 4 backup rule files.
 * - `jetpref_datastore` (which holds API keys and proxy passwords) is strictly excluded from
 *   cloud backup and API 26-27 full backup, and is only allowed in device-to-device transfer.
 */
class BackupXmlRulesTest {

    private fun resFile(relativePath: String): File {
        val direct = File("src/main/res/$relativePath")
        if (direct.isFile) return direct
        val fromRoot = File("app/src/main/res/$relativePath")
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun parse(relativePath: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resFile(relativePath)).documentElement

    private fun includesOf(element: Element): List<Element> {
        val nodes = element.getElementsByTagName("include")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun List<Element>.has(domain: String, path: String): Boolean =
        any { it.getAttribute("domain") == domain && it.getAttribute("path") == path }

    @Test
    fun `api 26-27 backup_rules includes prompts and excludes jetpref_datastore`() {
        val includes = includesOf(parse("xml/backup_rules.xml"))
        assertTrue(includes.has("database", "prompts.db"))
        assertFalse(includes.has("root", "jetpref_datastore"))
    }

    @Test
    fun `api 28-30 backup_rules includes prompts and restricts jetpref_datastore to deviceToDeviceTransfer`() {
        val includes = includesOf(parse("xml-v28/backup_rules.xml"))
        assertTrue(includes.has("database", "prompts.db"))
        val jetpref = includes.filter { it.getAttribute("path") == "jetpref_datastore" }
        assertEquals(1, jetpref.size)
        assertEquals("deviceToDeviceTransfer", jetpref.single().getAttribute("requireFlags"))
    }

    @Test
    fun `data_extraction_rules and xml-v31 backup_rules include prompts in both and exclude jetpref_datastore from cloud`() {
        for (file in listOf("xml/data_extraction_rules.xml", "xml-v31/backup_rules.xml")) {
            val root = parse(file)
            val cloud = root.getElementsByTagName("cloud-backup").item(0) as Element
            val transfer = root.getElementsByTagName("device-transfer").item(0) as Element
            val cloudIncludes = includesOf(cloud)
            val transferIncludes = includesOf(transfer)

            assertTrue(cloudIncludes.has("database", "prompts.db"), "$file cloud-backup missing prompts.db")
            assertFalse(cloudIncludes.has("root", "jetpref_datastore"), "$file cloud-backup must exclude jetpref_datastore")
            assertTrue(transferIncludes.has("database", "prompts.db"), "$file device-transfer missing prompts.db")
            assertTrue(transferIncludes.has("root", "jetpref_datastore"), "$file device-transfer missing jetpref_datastore")
        }
    }
}
