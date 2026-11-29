package com.periscopiq.android

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProductionSourcePrivacyGuardTest {
    @Test
    fun `scanner detects forbidden APIs in a planted snippet`() {
        val plantedSnippet = """val preferences = context.getSharedPreferences("settings", 0)"""

        assertNotNull(findForbiddenApi(plantedSnippet))
    }

    @Test
    fun `production sources do not use persistent storage or device identifiers`() {
        val sourceRoot = Path.of("src/main")
        assertTrue(Files.isDirectory(sourceRoot), "Missing production source directory: $sourceRoot")

        val violations = Files.walk(sourceRoot).use { paths ->
            paths
                .filter(Files::isRegularFile)
                .filter { it.isSourceFile() }
                .flatMap { path ->
                    val content = Files.readString(path)
                    val match = findForbiddenApi(content)
                    if (match == null) {
                        java.util.stream.Stream.empty()
                    } else {
                        java.util.stream.Stream.of("$path contains forbidden API '$match'")
                    }
                }
                .toList()
        }

        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    private fun Path.isSourceFile(): Boolean =
        fileName.toString().substringAfterLast('.', "").lowercase() in
            setOf("kt", "java", "xml", "properties", "json", "txt", "pro")

    private fun findForbiddenApi(source: String): String? =
        forbiddenApis.firstNotNullOfOrNull { pattern -> pattern.find(source)?.value }

    private companion object {
        val forbiddenApis = listOf(
            Regex("""\b(?:Encrypted)?SharedPreferences\b""", RegexOption.IGNORE_CASE),
            Regex("""\bSettings\s*\.\s*Secure\b""", RegexOption.IGNORE_CASE),
            Regex("""\bANDROID_ID\b""", RegexOption.IGNORE_CASE),
            Regex("""\badvertisingId\b""", RegexOption.IGNORE_CASE),
            Regex("""\bAdvertisingIdClient\b""", RegexOption.IGNORE_CASE),
            Regex("""\bUserDefaults\b""", RegexOption.IGNORE_CASE),
            Regex("""\blocalStorage\b""", RegexOption.IGNORE_CASE),
            Regex("""\bMMKV\b""", RegexOption.IGNORE_CASE),
            Regex("""\bDataStore\b""", RegexOption.IGNORE_CASE),
            Regex("""\bgetSharedPreferences\b""", RegexOption.IGNORE_CASE),
            Regex("""\bPreferenceManager\b""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:File|Files|FileInputStream|FileOutputStream|RandomAccessFile|FileChannel)\b"""),
            Regex(
                """\b(?:openFileInput|openFileOutput|getFilesDir|getCacheDir|getNoBackupFilesDir|getExternalFilesDir|getExternalCacheDir|getDatabasePath|openOrCreateDatabase)\b""",
            ),
            Regex("""\b(?:getSerial|getImei|getMeid|getDeviceId|getSubscriberId|getSimSerialNumber)\b"""),
            Regex("""\b(?:SERIAL|serialNumber)\b""", RegexOption.IGNORE_CASE),
        )
    }
}
