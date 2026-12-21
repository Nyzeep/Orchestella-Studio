package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.AboutLinks
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.ReleaseSelector
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.update.UpdateCoordinator

/** Only repository-owned destinations are accepted, never an arbitrary URL from Dart. */
internal class AboutChannel(private val activity: Activity, messenger: BinaryMessenger) {
    private val channel = MethodChannel(messenger, "orchestella/about/v1")
    // The engine already owns this attachment for secondary pages. Keep the other
    // operations on a separate channel and release them at the same detach boundary.
    private val pages = SecondaryPageChannel(activity, messenger)
    private val center = UpdateCoordinator.center(activity)
    private val settings = SettingsManager(activity.applicationContext)
    private val version = BuildConfig.VERSION_NAME
    private val trial = BuildConfig.BUILD_TYPE == "preview"
    private var attached = true

    init {
        channel.setMethodCallHandler { call, reply ->
            if (trial && call.method in setOf("check", "refresh", "releases", "download")) {
                reply.error("PREVIEW_CHANNEL", "体验版请从原安装来源获取更新", null)
                return@setMethodCallHandler
            }
            when (call.method) {
                "read" -> reply.success(snapshot("CACHED"))
                "refresh" -> {
                    if (settings.isUpdateCheckEnabled && center.shouldCheck(System.currentTimeMillis())) {
                        val started = UpdateCoordinator.checkForAbout(activity, version, false) {
                            if (attached) reply.success(snapshot("CACHED"))
                        }
                        if (!started) reply.success(snapshot("CACHED"))
                    } else {
                        reply.success(snapshot("CACHED"))
                    }
                }
                "check" -> {
                    val started = UpdateCoordinator.checkForAbout(activity, version, true) { result ->
                        if (attached) reply.success(snapshot(result.name))
                    }
                    if (!started) reply.success(snapshot("BUSY"))
                }
                "author" -> open(AboutLinks.AUTHOR_GITHUB_URL, reply)
                "project" -> open(AboutLinks.PROJECT_REPO_URL, reply)
                "releases" -> open(ReleaseSelector.RELEASES_PAGE, reply)
                "download" -> {
                    // pending() validates SemVer and requires a strictly newer version.
                    val tag = center.pending(version)?.version()
                    if (tag == null || tag != call.arguments) {
                        reply.error("STALE_UPDATE", "请重新检查更新", null)
                    } else {
                        open(ReleaseSelector.RELEASES_PAGE + "/tag/" + Uri.encode(tag), reply)
                    }
                }
                else -> reply.notImplemented()
            }
        }
    }

    private fun snapshot(status: String): Map<String, Any?> {
        val pending = if (trial) null else center.pending(version)
        return mapOf(
            "author" to activity.getString(R.string.about_author_name),
            "authorUrl" to AboutLinks.AUTHOR_GITHUB_URL,
            "avatarUrl" to AboutLinks.AUTHOR_AVATAR_URL,
            "projectUrl" to AboutLinks.PROJECT_REPO_URL,
            "status" to status,
            "version" to pending?.version(),
            "summary" to pending?.summary(),
            "automatic" to (!trial && settings.isUpdateCheckEnabled),
            "due" to (!trial && settings.isUpdateCheckEnabled && center.shouldCheck(System.currentTimeMillis())),
        )
    }

    private fun open(url: String, reply: MethodChannel.Result) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            reply.success(null)
        } catch (_: ActivityNotFoundException) {
            reply.error("NO_BROWSER", "没有可用的浏览器", null)
        } catch (_: SecurityException) {
            reply.error("DENIED", "系统未允许打开链接", null)
        }
    }

    fun detach() {
        attached = false
        pages.detach()
        channel.setMethodCallHandler(null)
    }
}
