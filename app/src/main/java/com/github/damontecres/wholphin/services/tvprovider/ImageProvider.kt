package com.github.damontecres.wholphin.services.tvprovider

import android.content.ContentProvider
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.github.damontecres.wholphin.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlin.io.encoding.Base64

/**
 * Serves images to the Android TV home screen (TV provider channels).
 *
 * This provider is exported so the launcher can read it, which means any app on the device can
 * call it. To stop it being used as an open proxy, every [Uri] made by [getImageUri] carries an
 * HMAC of the source URL, keyed by a device-specific key in the Android Keystore. [openFile]
 * refuses any request whose signature does not match, and only fetches http(s) URLs.
 */
class ImageProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri) = null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ) = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ) = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    private val okHttpClient = OkHttpClient()

    suspend fun loadBitmap(url: String): Bitmap? =
        withContext(Dispatchers.IO) {
            val call = okHttpClient.newCall(Request.Builder().url(url).build())
            coroutineContext.job.invokeOnCompletion { call.cancel() }

            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val contentLength = response.body.contentLength()
                if (contentLength > MAX_IMAGE_BYTES) {
                    throw IOException("Image too large: $contentLength bytes")
                }
                val bytes = readLimited(response.body.byteStream(), MAX_IMAGE_BYTES)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor? {
        if (mode != "r") throw FileNotFoundException("Read-only provider")
        val src = uri.getQueryParameter(PARAM_SRC) ?: throw FileNotFoundException("Missing src")
        val sig = uri.getQueryParameter(PARAM_SIG) ?: throw FileNotFoundException("Missing signature")
        val scheme = src.toHttpUrlOrNull()?.scheme
        if (scheme != "http" && scheme != "https") {
            throw FileNotFoundException("Unsupported URL")
        }
        if (!verify(src, sig)) {
            Timber.w("ImageProvider rejected an unsigned or tampered request")
            throw FileNotFoundException("Invalid signature")
        }
        val (read, write) = ParcelFileDescriptor.createReliablePipe()

        scope.launch {
            try {
                val bitmap =
                    loadBitmap(src)
                        ?: throw IOException("Undecodable image")
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    bitmap.compress(webpFormat, COMPRESSION_QUALITY, out)
                }
                bitmap.recycle()
            } catch (e: Throwable) {
                // Throwable on purpose: also catches OutOfMemoryError
                runCatching { write.closeWithError(e.message) }
            }
        }
        return read
    }

    @Suppress("DEPRECATION")
    private val webpFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }

    companion object {
        private const val COMPRESSION_QUALITY = 95

        /** Largest image the provider will download, in bytes */
        private const val MAX_IMAGE_BYTES = 10L * 1024 * 1024

        private const val PARAM_SRC = "src"
        private const val PARAM_SIG = "sig"

        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val HMAC_KEY_ALIAS = "Wholphin-ImageProvider-Hmac"
        private const val HMAC_ALGORITHM = "HmacSHA256"

        /**
         * Get a [Uri] that uses the [ImageProvider] to load an image. The input should be a valid
         * Jellyfin image URL created using the SDK.
         *
         * @return the [Uri], or null if the URL could not be signed (for example, a broken Keystore)
         */
        fun getImageUri(src: String): Uri? {
            val sig =
                try {
                    sign(src)
                } catch (ex: Exception) {
                    Timber.e(ex, "Could not sign ImageProvider URL")
                    return null
                }
            return Uri
                .Builder()
                .scheme("content")
                .authority("${BuildConfig.APPLICATION_ID}.services.tvprovider.ImageProvider")
                .appendQueryParameter(PARAM_SRC, src)
                .appendQueryParameter(PARAM_SIG, sig)
                .appendQueryParameter("v", BuildConfig.VERSION_NAME)
                .build()
        }

        private fun getOrCreateHmacKey(): SecretKey {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
            keyStore.load(null)
            (keyStore.getKey(HMAC_KEY_ALIAS, null) as? SecretKey)?.let { return it }

            val keyGenerator =
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE_PROVIDER)
            keyGenerator.init(
                KeyGenParameterSpec
                    .Builder(HMAC_KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .build(),
            )
            return keyGenerator.generateKey()
        }

        private fun mac(src: String): ByteArray =
            Mac.getInstance(HMAC_ALGORITHM).run {
                init(getOrCreateHmacKey())
                doFinal(src.toByteArray(Charsets.UTF_8))
            }

        private fun sign(src: String): String = Base64.UrlSafe.encode(mac(src))

        private fun verify(
            src: String,
            sig: String,
        ): Boolean =
            try {
                MessageDigest.isEqual(mac(src), Base64.UrlSafe.decode(sig))
            } catch (ex: Exception) {
                Timber.w(ex, "Error verifying ImageProvider signature")
                false
            }

        private fun readLimited(
            input: InputStream,
            maxBytes: Long,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw IOException("Image larger than $maxBytes bytes")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}
