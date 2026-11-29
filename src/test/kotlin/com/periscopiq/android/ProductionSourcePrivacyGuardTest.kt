package com.periscopiq.android

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProductionSourcePrivacyGuardTest {
    @Test
    fun `scanner detects storage identifier and IP APIs in planted snippets`() {
        val plantedSnippets = listOf(
            """val preferences = context.getSharedPreferences("settings", 0)""",
            """val cookies = CookieManager.getInstance()""",
            """val storage = AsyncStorage.getItem("device")""",
            """val id = Settings.Secure.getString(resolver, Settings.Secure.ANDROID_ID)""",
            """val fingerprint = Build.FINGERPRINT""",
            """val address = InetAddress.getByName(host).hostAddress""",
        )
        plantedSnippets.forEach { snippet ->
            assertNotNull(findForbiddenApi(snippet), "Scanner missed: $snippet")
        }
    }

    @Test
    fun `G6 production sources do not use storage identifiers or IP APIs`() {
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
            Regex("""\bNSUserDefaults\b""", RegexOption.IGNORE_CASE),
            Regex("""\blocalStorage\b""", RegexOption.IGNORE_CASE),
            Regex("""\bsessionStorage\b""", RegexOption.IGNORE_CASE),
            Regex("""\bIndexedDB\b""", RegexOption.IGNORE_CASE),
            Regex("""\bAsyncStorage\b""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:CookieManager|CookieHandler|CookieStore|WebStorage)\b""", RegexOption.IGNORE_CASE),
            Regex(
                """\b(?:SQLiteDatabase|SQLiteOpenHelper|RoomDatabase|EncryptedFile|AtomicFile|WebViewDatabase)\b""",
                RegexOption.IGNORE_CASE,
            ),
            Regex("""\b(?:Keychain|KeyStore)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bMMKV\b""", RegexOption.IGNORE_CASE),
            Regex("""\bDataStore\b""", RegexOption.IGNORE_CASE),
            Regex("""\bPreferenceDataStore\b""", RegexOption.IGNORE_CASE),
            Regex("""\bgetSharedPreferences\b""", RegexOption.IGNORE_CASE),
            Regex("""\bgetPreferences\b""", RegexOption.IGNORE_CASE),
            Regex("""\bPreferenceManager\b""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:File|Files|FileInputStream|FileOutputStream|RandomAccessFile|FileChannel)\b"""),
            Regex(
                """\b(?:openFileInput|openFileOutput|getFilesDir|getCacheDir|getNoBackupFilesDir|getExternalFilesDir|getExternalCacheDir|getDatabasePath|openOrCreateDatabase|getDir)\b""",
            ),
            Regex("""\b(?:getSerial|getImei|getMeid|getDeviceId|getSubscriberId|getSimSerialNumber)\b"""),
            Regex("""\b(?:SERIAL|serialNumber)\b""", RegexOption.IGNORE_CASE),
            Regex(
                """\bBuild\s*\.\s*(?:FINGERPRINT|SERIAL|MODEL|MANUFACTURER|HARDWARE|PRODUCT|BOARD|BRAND)\b""",
                RegexOption.IGNORE_CASE,
            ),
            Regex(
                """\b(?:identifierForVendor|IDFA|IDFV|GAID|OAID|AppSetId|FirebaseInstallations|MediaDrm|getUniqueId|getInstallationId)\b""",
                RegexOption.IGNORE_CASE,
            ),
            Regex(
                """\b(?:InetAddress|getHostAddress|getCanonicalHostName|clientIp|ipAddress|remoteIp|remoteAddress)\b""",
                RegexOption.IGNORE_CASE,
            ),
            Regex("""\b(?:X-Forwarded-For|CF-Connecting-IP)\b""", RegexOption.IGNORE_CASE),
        )
    }
}
