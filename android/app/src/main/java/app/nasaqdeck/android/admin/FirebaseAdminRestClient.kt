package app.nasaqdeck.android.admin

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID

data class ServiceAccountCredentials(
    val projectId: String,
    val clientEmail: String,
    val privateKeyPem: String,
    val tokenUri: String
)

data class RemoteForceUpdateState(
    val forceUpdateEnabled: Boolean = false,
    val minRequiredVersionCode: Long = 10023L,
    val latestVersionName: String = "1.9.10",
    val updateApkUrl: String = "",
    val apkpureStoreUrl: String = "https://apkpure.com/ar/p/app.nasaqdeck.android",
    val releaseNotes: String = ""
)

object FirebaseAdminRestClient {
    const val DEFAULT_PROJECT_ID = "nsrdekeks"
    const val DEFAULT_STORAGE_BUCKET = "nsrdekeks.firebasestorage.app"
    private const val SCOPES =
        "https://www.googleapis.com/auth/firebase.messaging " +
            "https://www.googleapis.com/auth/firebase.remoteconfig " +
            "https://www.googleapis.com/auth/devstorage.read_write"

    fun parseServiceAccount(jsonText: String): Result<ServiceAccountCredentials> = runCatching {
        val obj = JSONObject(jsonText.trim())
        val projectId = obj.optString("project_id").trim()
        val clientEmail = obj.optString("client_email").trim()
        val privateKey = obj.optString("private_key").trim()
        val tokenUri = obj.optString("token_uri", "https://oauth2.googleapis.com/token")
            .ifBlank { "https://oauth2.googleapis.com/token" }
        require(projectId.isNotBlank()) { "حقل project_id مفقود من ملف Service Account JSON" }
        require(clientEmail.isNotBlank()) { "حقل client_email مفقود" }
        require(privateKey.contains("PRIVATE KEY")) { "حقل private_key غير صالح" }
        ServiceAccountCredentials(
            projectId = projectId,
            clientEmail = clientEmail,
            privateKeyPem = privateKey,
            tokenUri = tokenUri
        )
    }

    suspend fun fetchAccessToken(creds: ServiceAccountCredentials): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val nowSec = System.currentTimeMillis() / 1000L
            val headerJson = JSONObject().apply {
                put("alg", "RS256")
                put("typ", "JWT")
            }.toString()

            val claimsJson = JSONObject().apply {
                put("iss", creds.clientEmail)
                put("scope", SCOPES)
                put("aud", creds.tokenUri)
                put("iat", nowSec)
                put("exp", nowSec + 3500L)
            }.toString()

            val flags = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
            val headerB64 = Base64.encodeToString(headerJson.toByteArray(Charsets.UTF_8), flags)
            val claimsB64 = Base64.encodeToString(claimsJson.toByteArray(Charsets.UTF_8), flags)
            val signingInput = "$headerB64.$claimsB64"

            val cleanedPem = creds.privateKeyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("\\n", "")
                .replace("\n", "")
                .replace("\r", "")
                .trim()
            val keyBytes = Base64.decode(cleanedPem, Base64.DEFAULT)
            val keySpec = PKCS8EncodedKeySpec(keyBytes)
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)

            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(privateKey)
            signer.update(signingInput.toByteArray(Charsets.UTF_8))
            val sigB64 = Base64.encodeToString(signer.sign(), flags)
            val jwt = "$signingInput.$sigB64"

            val formBody = "grant_type=${URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", "UTF-8")}" +
                "&assertion=${URLEncoder.encode(jwt, "UTF-8")}"

            val conn = (URL(creds.tokenUri).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val responseText = readResponseText(conn)
            conn.disconnect()
            if (code !in 200..299) {
                error("فشل مصادقة Firebase OAuth ($code): $responseText")
            }
            val token = JSONObject(responseText).optString("access_token")
            require(token.isNotBlank()) { "لم يتم استلام access_token من Google OAuth" }
            token
        }
    }

    suspend fun sendBroadcastNotification(
        creds: ServiceAccountCredentials,
        title: String,
        body: String,
        triggerForceUpdateRefresh: Boolean,
        forceUpdateMinCode: Long? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val token = fetchAccessToken(creds).getOrThrow()
            val payload = JSONObject().apply {
                put("message", JSONObject().apply {
                    put("topic", "all_users")
                    put("notification", JSONObject().apply {
                        put("title", title)
                        put("body", body)
                    })
                    put("data", JSONObject().apply {
                        put("title", title)
                        put("body", body)
                        put("force_update", if (triggerForceUpdateRefresh) "true" else "false")
                        if (forceUpdateMinCode != null && forceUpdateMinCode > 0L) {
                            put("force_update_min_code", forceUpdateMinCode.toString())
                        }
                    })
                    put("android", JSONObject().apply {
                        put("priority", "HIGH")
                        put("notification", JSONObject().apply {
                            put("channel_id", "nasaq_announcements_v1")
                            put("sound", "default")
                        })
                    })
                })
            }

            val endpoint = "https://fcm.googleapis.com/v1/projects/${creds.projectId}/messages:send"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val resp = readResponseText(conn)
            conn.disconnect()
            if (code !in 200..299) {
                error("فشل إرسال الإشعار ($code): $resp")
            }

            // CRITICAL: Android suppresses onMessageReceived for background notification+data pushes.
            // Send a companion HIGH-priority DATA-ONLY push so background devices immediately wake up and refresh!
            if (triggerForceUpdateRefresh) {
                runCatching {
                    val dataOnlyPayload = JSONObject().apply {
                        put("message", JSONObject().apply {
                            put("topic", "all_users")
                            put("data", JSONObject().apply {
                                put("title", title)
                                put("body", body)
                                put("force_update", "true")
                                if (forceUpdateMinCode != null && forceUpdateMinCode > 0L) {
                                    put("force_update_min_code", forceUpdateMinCode.toString())
                                }
                                put("ts", System.currentTimeMillis().toString())
                            })
                            put("android", JSONObject().apply {
                                put("priority", "HIGH")
                            })
                        })
                    }
                    val dConn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 15_000
                        readTimeout = 20_000
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    }
                    dConn.outputStream.use { it.write(dataOnlyPayload.toString().toByteArray(Charsets.UTF_8)) }
                    dConn.responseCode
                    dConn.disconnect()
                }
            }

            val msgName = runCatching { JSONObject(resp).optString("name") }.getOrDefault("")
            msgName.ifBlank { "sent" }
        }
    }

    suspend fun uploadApkToFirebaseStorage(
        context: Context,
        creds: ServiceAccountCredentials,
        bucketName: String,
        apkUri: Uri,
        objectPath: String,
        onProgress: (percent: Int, uploadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val token = fetchAccessToken(creds).getOrThrow()
            val cleanBucket = bucketName.trim().ifBlank { "${creds.projectId}.firebasestorage.app" }
            val downloadToken = UUID.randomUUID().toString()
            val boundary = "----NasaqDeckBoundary${UUID.randomUUID().toString().replace("-", "")}"

            val totalBytes = queryUriFileSize(context, apkUri)
            val metaJson = JSONObject().apply {
                put("name", objectPath)
                put("contentType", "application/vnd.android.package-archive")
                put("metadata", JSONObject().apply {
                    put("firebaseStorageDownloadTokens", downloadToken)
                })
            }.toString()

            val headerPart = buildString {
                append("--").append(boundary).append("\r\n")
                append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                append(metaJson).append("\r\n")
                append("--").append(boundary).append("\r\n")
                append("Content-Type: application/vnd.android.package-archive\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)

            val footerPart = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)

            val encodedName = URLEncoder.encode(objectPath, "UTF-8")
            val uploadUrl = "https://storage.googleapis.com/upload/storage/v1/b/${URLEncoder.encode(cleanBucket, "UTF-8")}/o?uploadType=multipart&name=$encodedName"

            val conn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 25_000
                readTimeout = 120_000
                setChunkedStreamingMode(64 * 1024)
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
            }

            DataOutputStream(conn.outputStream).use { out ->
                out.write(headerPart)
                val inputStream = context.contentResolver.openInputStream(apkUri)
                    ?: error("تعذر قراءة ملف APK المحدد من الهاتف")
                inputStream.use { input ->
                    val buf = ByteArray(32 * 1024)
                    var uploaded = 0L
                    var lastReportedPct = -1
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        uploaded += read
                        val pct = if (totalBytes > 0L) {
                            ((uploaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                        } else {
                            -1
                        }
                        if (pct != lastReportedPct || uploaded % (256 * 1024) == 0L) {
                            lastReportedPct = pct
                            withContext(Dispatchers.Main) {
                                onProgress(pct, uploaded, totalBytes)
                            }
                        }
                    }
                }
                out.write(footerPart)
                out.flush()
            }

            val code = conn.responseCode
            val resp = readResponseText(conn)
            conn.disconnect()
            if (code !in 200..299) {
                error("فشل رفع APK إلى Firebase Storage ($code): $resp")
            }

            withContext(Dispatchers.Main) {
                onProgress(100, totalBytes.coerceAtLeast(1L), totalBytes.coerceAtLeast(1L))
            }

            val encodedObjectForFirebase = URLEncoder.encode(objectPath, "UTF-8")
            "https://firebasestorage.googleapis.com/v0/b/$cleanBucket/o/$encodedObjectForFirebase?alt=media&token=$downloadToken"
        }
    }

    suspend fun fetchRemoteConfigState(
        creds: ServiceAccountCredentials
    ): Result<RemoteForceUpdateState> = withContext(Dispatchers.IO) {
        runCatching {
            val token = fetchAccessToken(creds).getOrThrow()
            val endpoint = "https://firebaseremoteconfig.googleapis.com/v1/projects/${creds.projectId}/remoteConfig"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            val code = conn.responseCode
            val body = readResponseText(conn)
            conn.disconnect()
            if (code !in 200..299) {
                error("تعذر قراءة Remote Config ($code): $body")
            }
            val root = JSONObject(body.ifBlank { "{}" })
            val params = root.optJSONObject("parameters") ?: JSONObject()

            fun strParam(key: String, def: String): String {
                return params.optJSONObject(key)
                    ?.optJSONObject("defaultValue")
                    ?.optString("value", def)
                    ?.ifBlank { def } ?: def
            }

            RemoteForceUpdateState(
                forceUpdateEnabled = strParam("force_update_enabled", "false").equals("true", ignoreCase = true),
                minRequiredVersionCode = strParam("min_required_version_code", "10023").toLongOrNull() ?: 10023L,
                latestVersionName = strParam("latest_version_name", "1.9.10"),
                updateApkUrl = strParam("update_apk_url", ""),
                apkpureStoreUrl = strParam("apkpure_store_url", "https://apkpure.com/ar/p/app.nasaqdeck.android"),
                releaseNotes = strParam("update_release_notes", "")
            )
        }
    }

    suspend fun publishRemoteConfigForceUpdate(
        creds: ServiceAccountCredentials,
        state: RemoteForceUpdateState
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = fetchAccessToken(creds).getOrThrow()
            val endpoint = "https://firebaseremoteconfig.googleapis.com/v1/projects/${creds.projectId}/remoteConfig"

            // Retry once automatically on HTTP 412 (ETag race/mismatch) and preserve existing valueType to avoid HTTP 400!
            var lastError = ""
            for (attempt in 1..2) {
                val getConn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("Authorization", "Bearer $token")
                }
                val getCode = getConn.responseCode
                val rawEtag = getConn.getHeaderField("ETag")?.trim().orEmpty()
                val etag = if (rawEtag.isBlank()) "*" else rawEtag
                val currentBody = readResponseText(getConn)
                getConn.disconnect()

                val root = if (getCode in 200..299 && currentBody.isNotBlank()) {
                    runCatching { JSONObject(currentBody) }.getOrElse { JSONObject() }
                } else {
                    JSONObject()
                }
                val params = root.optJSONObject("parameters") ?: JSONObject()

                fun putSafeParam(key: String, value: String, fallbackType: String = "STRING") {
                    val existing = params.optJSONObject(key)
                    // Preserve console parameter's existing valueType (e.g. STRING vs BOOLEAN/NUMBER) to prevent HTTP 400!
                    val existingType = existing?.optString("valueType")?.takeIf { it.isNotBlank() } ?: fallbackType
                    val entry = existing ?: JSONObject()
                    entry.put("defaultValue", JSONObject().apply { put("value", value) })
                    entry.put("valueType", existingType)
                    params.put(key, entry)
                }

                putSafeParam("force_update_enabled", if (state.forceUpdateEnabled) "true" else "false", "BOOLEAN")
                putSafeParam("min_required_version_code", state.minRequiredVersionCode.toString(), "NUMBER")
                putSafeParam("latest_version_name", state.latestVersionName.trim(), "STRING")
                putSafeParam("update_apk_url", state.updateApkUrl.trim(), "STRING")
                putSafeParam("apkpure_store_url", state.apkpureStoreUrl.trim(), "STRING")
                putSafeParam("update_release_notes", state.releaseNotes.trim(), "STRING")

                root.put("parameters", params)

                val putConn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    doOutput = true
                    connectTimeout = 15_000
                    readTimeout = 20_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("If-Match", if (attempt == 2) "*" else etag)
                }
                putConn.outputStream.use { it.write(root.toString().toByteArray(Charsets.UTF_8)) }

                val putCode = putConn.responseCode
                val putBody = readResponseText(putConn)
                putConn.disconnect()
                if (putCode in 200..299) return@runCatching
                lastError = "فشل نشر Remote Config ($putCode): $putBody"
                if (putCode != 412 && putCode != 400) break
            }
            error(lastError.ifBlank { "فشل نشر Remote Config" })
        }
    }

    fun queryDisplayName(context: Context, uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "NasaqDeck-update.apk"
    }

    private fun queryUriFileSize(context: Context, uri: Uri): Long {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            }
        }.getOrNull() ?: -1L
    }

    private fun readResponseText(conn: HttpURLConnection): String {
        val stream = runCatching {
            if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        }.getOrNull() ?: return ""
        return stream.bufferedReader().use(BufferedReader::readText)
    }
}
