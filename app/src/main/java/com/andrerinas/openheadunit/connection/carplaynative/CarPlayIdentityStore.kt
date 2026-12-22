package com.andrerinas.openheadunit.connection.carplaynative

import android.content.Context
import android.os.Build
import android.util.Base64
import com.example.CarPlayHandshakeLog
import java.io.File

/**
 * Single unified CarPlay identity loader shared across:
 * - Bluetooth iAP2 authentication (REQUEST_CERTIFICATE / REQUEST_CHALLENGE)
 * - AirPlay /auth-setup, /pair-setup, /pair-verify
 * - Setup Wizard import & Diagnostics / HardwareProbe status reporting
 *
 * Primary location: `noBackupFilesDir/offline-mfi/{certificate.p7b,identity.pk8}`.
 * Automatically migrates legacy files from `noBackupFilesDir/carplay/` or `filesDir/diplay_auth/`,
 * and falls back to bundled `assets/offline-mfi/` or `assets/carplay/` if present.
 */
object CarPlayIdentityStore {

    enum class Source {
        IMPORTED,
        BUNDLED,
        INVALID,
        MISSING
    }

    data class Loaded(
        val certificate: ByteArray,
        val privateKeyPkcs8: ByteArray,
        val signer: FileSigner,
        val source: Source
    )

    private const val DIR_PRIMARY = "offline-mfi"
    private const val DIR_LEGACY_CARPLAY = "carplay"
    private const val DIR_LEGACY_DIPLAY = "diplay_auth"
    private const val FILE_CERT = "certificate.p7b"
    private const val FILE_KEY = "identity.pk8"

    private val lock = Any()
    @Volatile private var cached: Loaded? = null
    @Volatile private var cachedSource: Source? = null

    fun basePrivateDir(context: Context): File =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) context.noBackupFilesDir else context.filesDir

    fun primaryDir(context: Context): File = File(basePrivateDir(context), DIR_PRIMARY)

    fun certificateFile(context: Context): File = File(primaryDir(context), FILE_CERT)

    fun keyFile(context: Context): File = File(primaryDir(context), FILE_KEY)

    fun invalidate() {
        synchronized(lock) {
            cached = null
            cachedSource = null
        }
    }

    fun saveImported(
        context: Context,
        identity: CarPlayIdentityImport.Result.Ok,
        sdk: Int = Build.VERSION.SDK_INT,
        backupAllowed: Boolean = CarPlayIdentityFile.backupAllowed(context)
    ): Boolean {
        if (!CarPlayIdentityFile.storable(sdk, backupAllowed)) return false
        val appCtx = context.applicationContext
        val dir = primaryDir(appCtx)
        dir.mkdirs()
        val certBytes = identity.certificate
        val keyBytes = identity.key.encoded
        certificateFile(appCtx).writeBytes(certBytes)
        keyFile(appCtx).writeBytes(keyBytes)

        // Keep legacy mirror cleared or unused; primary is always offline-mfi.
        synchronized(lock) {
            cached = Loaded(
                certificate = certBytes,
                privateKeyPkcs8 = keyBytes,
                signer = FileSigner(certBytes, identity.key),
                source = Source.IMPORTED
            )
            cachedSource = Source.IMPORTED
        }
        CarPlayHandshakeLog.record("Identity saved to offline-mfi (valid P7B + PK8, ${certBytes.size}B/${keyBytes.size}B)")
        return true
    }

    fun load(
        context: Context,
        base64: (String) -> ByteArray = { Base64.decode(it, Base64.DEFAULT) },
        sdk: Int = Build.VERSION.SDK_INT,
        backupAllowed: Boolean = CarPlayIdentityFile.backupAllowed(context)
    ): Loaded? {
        if (!CarPlayIdentityFile.storable(sdk, backupAllowed)) return null
        val appCtx = context.applicationContext
        synchronized(lock) {
            cached?.let { return it }

            // 1. Primary: noBackupFilesDir/offline-mfi/
            val primaryCert = certificateFile(appCtx)
            val primaryKey = keyFile(appCtx)
            if (primaryCert.isFile && primaryKey.isFile) {
                parsePair(primaryCert.readBytes(), primaryKey.readBytes(), base64, Source.IMPORTED)?.let {
                    cached = it
                    cachedSource = Source.IMPORTED
                    return it
                }
                cachedSource = Source.INVALID
                return null
            }

            // 2. Legacy migration: noBackupFilesDir/carplay/
            val legacyDir = File(basePrivateDir(appCtx), DIR_LEGACY_CARPLAY)
            migrateFromDir(appCtx, legacyDir, base64)?.let { return it }

            // 3. Legacy migration: filesDir/diplay_auth/
            val diplayDir = File(appCtx.filesDir, DIR_LEGACY_DIPLAY)
            migrateFromDir(appCtx, diplayDir, base64)?.let { return it }

            // 4. Fallback: bundled assets/offline-mfi/ or assets/carplay/
            for (assetDir in listOf(DIR_PRIMARY, DIR_LEGACY_CARPLAY)) {
                loadFromAssets(appCtx, assetDir, base64)?.let { return it }
            }

            cachedSource = Source.MISSING
            return null
        }
    }

    fun signer(
        context: Context,
        base64: (String) -> ByteArray = { Base64.decode(it, Base64.DEFAULT) },
        sdk: Int = Build.VERSION.SDK_INT,
        backupAllowed: Boolean = CarPlayIdentityFile.backupAllowed(context)
    ): FileSigner? = load(context, base64, sdk, backupAllowed)?.signer

    fun certificateBytes(context: Context): ByteArray? = load(context)?.certificate

    fun keyBytes(context: Context): ByteArray? = load(context)?.privateKeyPkcs8

    fun present(
        context: Context,
        sdk: Int = Build.VERSION.SDK_INT,
        backupAllowed: Boolean = CarPlayIdentityFile.backupAllowed(context)
    ): Boolean {
        if (!CarPlayIdentityFile.storable(sdk, backupAllowed)) return false
        return load(context, sdk = sdk, backupAllowed = backupAllowed) != null
    }

    fun status(context: Context): Source {
        val loaded = load(context)
        if (loaded != null) return loaded.source
        return synchronized(lock) { cachedSource ?: Source.MISSING }
    }

    fun statusLine(context: Context): String = when (status(context)) {
        Source.IMPORTED -> "Key: Imported (valid P7B + PK8)"
        Source.BUNDLED -> "Key: Bundled (valid P7B + PK8)"
        Source.INVALID -> "Key: Invalid (re-import P7B + PK8)"
        Source.MISSING -> "Key: Missing (import P7B + PK8)"
    }

    private fun migrateFromDir(
        appCtx: Context,
        dir: File,
        base64: (String) -> ByteArray
    ): Loaded? {
        if (!dir.isDirectory) return null
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val certFile = files.firstOrNull {
            it.name.equals(FILE_CERT, true) || it.name.endsWith(".p7b", true) || it.name.contains("cert", true)
        }
        val keyFile = files.firstOrNull {
            it.name.equals(FILE_KEY, true) || it.name.endsWith(".pk8", true) || it.name.endsWith(".key", true)
        }
        if (certFile == null || keyFile == null) return null
        val certBytes = runCatching { certFile.readBytes() }.getOrNull() ?: return null
        val keyBytes = runCatching { keyFile.readBytes() }.getOrNull() ?: return null
        val ok = CarPlayIdentityImport.parse(certBytes, keyBytes, base64) as? CarPlayIdentityImport.Result.Ok
            ?: return null
        runCatching {
            val dstDir = primaryDir(appCtx)
            dstDir.mkdirs()
            certificateFile(appCtx).writeBytes(ok.certificate)
            keyFile(appCtx).writeBytes(ok.key.encoded)
        }
        val loaded = Loaded(
            certificate = ok.certificate,
            privateKeyPkcs8 = ok.key.encoded,
            signer = FileSigner(ok.certificate, ok.key),
            source = Source.IMPORTED
        )
        cached = loaded
        cachedSource = Source.IMPORTED
        CarPlayHandshakeLog.record("Identity migrated from ${dir.name}/ to offline-mfi/ (valid P7B + PK8)")
        return loaded
    }

    private fun loadFromAssets(
        appCtx: Context,
        assetDir: String,
        base64: (String) -> ByteArray
    ): Loaded? {
        return try {
            val am = appCtx.assets
            val names = am.list(assetDir)?.toList().orEmpty()
            val certName = names.firstOrNull {
                it.equals(FILE_CERT, true) || it.endsWith(".p7b", true) || it.endsWith(".pem", true) || it.contains("cert", true)
            }
            val keyName = names.firstOrNull {
                it.equals(FILE_KEY, true) || it.endsWith(".pk8", true) || it.endsWith(".key", true) || it.contains("key", true)
            }
            if (certName == null || keyName == null) return null
            val certBytes = am.open("$assetDir/$certName").use { it.readBytes() }
            val keyBytes = am.open("$assetDir/$keyName").use { it.readBytes() }
            val loaded = parsePair(certBytes, keyBytes, base64, Source.BUNDLED) ?: return null
            cached = loaded
            cachedSource = Source.BUNDLED
            CarPlayHandshakeLog.record("Identity loaded from bundled assets/$assetDir/")
            loaded
        } catch (_: Throwable) {
            null
        }
    }

    private fun parsePair(
        certBytes: ByteArray,
        keyBytes: ByteArray,
        base64: (String) -> ByteArray,
        source: Source
    ): Loaded? {
        val ok = CarPlayIdentityImport.parse(certBytes, keyBytes, base64) as? CarPlayIdentityImport.Result.Ok
            ?: return null
        return Loaded(
            certificate = ok.certificate,
            privateKeyPkcs8 = ok.key.encoded,
            signer = FileSigner(ok.certificate, ok.key),
            source = source
        )
    }
}
