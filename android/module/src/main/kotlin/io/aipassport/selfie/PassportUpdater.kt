package io.aipassport.selfie

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class PassportUpdater private constructor(private val context: Context) {
    companion object {
        private var instance: PassportUpdater? = null
        fun get(context: Context): PassportUpdater = instance ?: PassportUpdater(context.applicationContext)
            .also { instance = it }
    }

    private val prefs = context.getSharedPreferences("passport_updates", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = UpdateCheckSession()
    private val repository = UpdateRepository()
    private val code = BuildConfig.VERSION_CODE.toLong()
    private val channels = if (Regex("beta|alpha|rc", RegexOption.IGNORE_CASE).containsMatchIn(BuildConfig.VERSION_NAME)) {
        listOf("stable", "beta")
    } else {
        listOf("stable")
    }
    private val presented = mutableSetOf<Long>()
    private var permissionPending: UpdateManifest? = null
    private val cache = File(context.cacheDir, "app-updates")

    var checking by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var dialog by mutableStateOf<UpdateManifest?>(null)
        private set
    var ignored by mutableStateOf(false)
        private set
    var working by mutableStateOf(false)
        private set
    var percent by mutableStateOf<Float?>(null)
        private set
    var ready by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun check(manual: Boolean) {
        if (working || !session.begin(manual)) return
        checking = true
        if (manual) message = null
        scope.launch {
            val results = channels.map { channel ->
                try {
                    Result.success(checkChannel(channel))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("PassportUpdate", "更新检查失败：$channel", failure)
                    Result.failure(failure)
                }
            }
            val cachedRequired = channels.mapNotNull { channel ->
                prefs.getString("$channel.manifest", null)?.let { raw ->
                    runCatching { UpdateManifest.parse(raw, channel) }.getOrNull()
                }
            }.filter { it.required(code) }
            val manualResult = session.finish()
            checking = false
            val fetched = results.mapNotNull { it.getOrNull() }
            val candidate = (fetched + cachedRequired).filter { it.versionCode > code }
                .maxByOrNull { it.versionCode }
            val required = (fetched + cachedRequired).any { it.required(code) }
            if (candidate == null) {
                if (results.all { it.isSuccess }) {
                    ignored = false
                    if (manualResult) message = "已是最新版本。"
                } else if (manualResult) {
                    message = "暂时无法检查更新，请稍后重试。"
                }
                return@launch
            }
            val update = if (required && !candidate.required(code)) candidate.copy(forcedThrough = code) else candidate
            if (manualResult || required ||
                (update.versionCode > prefs.getLong("skipped", 0) && presented.add(update.versionCode))) {
                if (dialog != update) {
                    ready = false
                    error = null
                    dialog = update
                }
                message = null
            }
        }
    }

    private suspend fun checkChannel(channel: String): UpdateManifest {
        val highest = prefs.getLong("$channel.revision", 0)
        val pointer = repository.pointer(channel, highest, prefs.getString("$channel.fingerprint", null))
        val manifest = repository.manifest(pointer)
        val previous = prefs.getString("$channel.manifest", null)?.let { UpdateManifest.parse(it, channel) }
        if (previous != null) {
            require(manifest.versionCode >= previous.versionCode && manifest.forcedThrough >= previous.forcedThrough)
            require(manifest.versionCode != previous.versionCode || manifest.sha == previous.sha)
        }
        prefs.edit().putLong("$channel.revision", pointer.revision)
            .putString("$channel.fingerprint", pointer.fingerprint)
            .putString("$channel.manifest", manifest.raw).apply()
        return manifest
    }

    fun dismiss(skip: Boolean) {
        val update = dialog ?: return
        if (working || update.required(code)) return
        if (skip) prefs.edit().putLong("skipped", update.versionCode).apply()
        presented.add(update.versionCode)
        ignored = !skip
        dialog = null
    }

    fun permissionResult(activity: ComponentActivity, authorize: (Intent) -> Unit) {
        val pending = permissionPending ?: return
        permissionPending = null
        if (dialog != pending) return
        if (context.packageManager.canRequestPackageInstalls()) install(activity, authorize)
        else error = "请允许此 App 安装未知应用，然后重试安装。"
    }

    fun install(activity: ComponentActivity, authorize: (Intent) -> Unit) {
        val update = dialog ?: return
        if (working || checking || permissionPending != null) return
        working = true
        percent = null
        error = null
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { obtain(update) }
                if (dialog != update) return@launch
                if (activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    ready = true
                    return@launch
                }
                if (!context.packageManager.canRequestPackageInstalls()) {
                    ready = true
                    permissionPending = update
                    authorize(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                } else {
                    ready = true
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
                    activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                permissionPending = null
                error = failure.message?.take(120) ?: "更新失败，请重试。"
                Log.w("PassportUpdate", "下载或安装失败", failure)
            } finally {
                working = false
            }
        }
    }

    private fun obtain(update: UpdateManifest): File {
        val folder = File(cache, "verified")
        check((folder.isDirectory || folder.mkdirs())) { "无法创建更新目录。" }
        val apk = File(folder, "${update.versionCode}-${update.sha}.apk")
        if (apk.exists()) {
            val hashValid = runCatching { verifyUpdateFile(apk, update.size, update.sha) }.isSuccess
            if (hashValid) {
                verifyIdentity(apk, update)
                return apk
            }
            check(apk.delete()) { "无法清理过期安装包。" }
        }
        val partial = File(cache, "passport.download.apk")
        try {
            updateSourceFallback(update.urls, { url ->
                UpdateHttp.download(url, partial, update) { amount ->
                    scope.launch { percent = amount }
                }
            }) { url, failure ->
                partial.delete()
                Log.d("PassportUpdate", "APK 镜像 ${java.net.URI(url).host} 不可用", failure)
            }
            verifyIdentity(partial, update)
            Files.move(partial.toPath(), apk.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            partial.delete()
        }
        folder.listFiles()?.filter { it != apk }?.forEach { it.delete() }
        return apk
    }

    private fun verifyIdentity(apk: File, update: UpdateManifest) {
        val manager = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val installed = manager.getPackageInfo(context.packageName, flags)
        val incoming = manager.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: error("无法读取 APK 身份。")
        val installedSigners = installed.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }.orEmpty().toSet()
        val incomingSigners = incoming.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }.orEmpty().toSet()
        verifyUpdateIdentity(context.packageName, update.versionCode, installedSigners,
            incoming.packageName, incoming.longVersionCode, incomingSigners)
        require(incoming.longVersionCode > installed.longVersionCode) { "已安装此版本或更新版本。" }
    }
}
