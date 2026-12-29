package com.mitv.familyhome

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import coil.ImageLoader
import coil.decode.SvgDecoder
import coil.load

object TvSystemHelper {

    @Volatile
    private var sharedImageLoader: ImageLoader? = null

    fun getImageLoader(context: Context): ImageLoader {
        return sharedImageLoader ?: synchronized(this) {
            sharedImageLoader ?: ImageLoader.Builder(context.applicationContext)
                .components { add(SvgDecoder.Factory()) }
                .crossfade(true)
                .build()
                .also { sharedImageLoader = it }
        }
    }

    fun launchYouTube(context: Context) {
        val candidates = listOf(
            "com.google.android.youtube.tv",
            "com.google.android.youtube",
            "com.liskovsoft.smarttubetv.beta",
            "com.teamsmart.videomanager.tv"
        )
        if (!launchFirstAvailable(context, candidates, keywordFallback = "youtube")) {
            Toast.makeText(context, "找不到 YouTube 應用程式", Toast.LENGTH_LONG).show()
        }
    }

    fun launchIphoneMirror(context: Context) {
        // TV Mirror（開源 AirPlay receiver）優先；未安裝時退回既有 AirScreen（保留不移除）
        val candidates = listOf(
            "io.github.ronakshishangia.tvmirror",
            "com.ionitech.airscreen",
            "com.ionitech.airscreen.tv",
            "com.waxrain.airplayer"
        )
        if (!launchFirstAvailable(context, candidates, keywordFallback = "airscreen")) {
            Toast.makeText(context, "找不到 iPhone 鏡像程式，請確認已安裝", Toast.LENGTH_LONG).show()
        }
    }

    fun openSystemSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "無法開啟系統設定", Toast.LENGTH_SHORT).show()
        }
    }

    /** KTV tile：預設直接切換 HDMI2（點唱機）；找不到 HDMI2 時退回訊號源選擇器。 */
    fun switchToKtv(context: Context) {
        val tvManager = context.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
        val inputs = runCatching { tvManager?.tvInputList.orEmpty() }.getOrDefault(emptyList())
        val hdmi2 = inputs.firstOrNull { info ->
            val label = info.loadLabel(context)?.toString().orEmpty()
            val normalized = (label + " " + info.id).uppercase()
                .replace(" ", "").replace("_", "").replace("-", "")
            normalized.contains("HDMI2")
        }
        if (hdmi2 != null) {
            switchToTvInput(context, hdmi2)
        } else {
            showInputSourcePicker(context)
        }
    }

    fun showInputSourcePicker(context: Context) {
        val tvManager = context.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
        val inputs = runCatching {
            tvManager?.tvInputList?.filter {
                it.type == TvInputInfo.TYPE_HDMI ||
                    it.type == TvInputInfo.TYPE_COMPOSITE ||
                    it.type == TvInputInfo.TYPE_COMPONENT ||
                    it.type == TvInputInfo.TYPE_VGA ||
                    it.type == TvInputInfo.TYPE_TUNER ||
                    it.isPassthroughInput
            }.orEmpty()
        }.getOrDefault(emptyList())

        if (inputs.isNotEmpty()) {
            val labels = inputs.map { info ->
                val label = info.loadLabel(context)?.toString().orEmpty()
                val base = if (label.isNotBlank()) label else info.id
                val normalized = (label + " " + info.id).uppercase().replace(" ", "").replace("_", "").replace("-", "")
                if (normalized.contains("HDMI2")) "HDMI 2 · KTV 點唱機" else base
            }.toTypedArray()

            AlertDialog.Builder(context)
                .setTitle("選擇訊號源")
                .setItems(labels) { _, which ->
                    switchToTvInput(context, inputs[which])
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        // 備援：嘗試開啟小米或 Android TV 系統內建訊號源切換器
        val fallbackIntents = listOf(
            Intent("com.android.tv.action.VIEW_INPUTS"),
            Intent("android.intent.action.VIEW", TvContract.Channels.CONTENT_URI)
        )
        for (intent in fallbackIntents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) {
                return
            }
        }

        val fallbackPackages = listOf(
            "com.xiaomi.tv.inputsource",
            "com.xiaomi.mitv.tvplayer",
            "com.google.android.tv",
            "com.android.tv"
        )
        if (!launchFirstAvailable(context, fallbackPackages, keywordFallback = "input")) {
            Toast.makeText(context, "請使用遙控器的「訊號源」按鍵切換 HDMI", Toast.LENGTH_LONG).show()
        }
    }

    private fun switchToTvInput(context: Context, input: TvInputInfo) {
        val switched = runCatching {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && input.isPassthroughInput) {
                TvContract.buildChannelUriForPassthroughInput(input.id)
            } else {
                TvContract.buildChannelsUriForInput(input.id)
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.isSuccess

        if (!switched) {
            Toast.makeText(context, "無法直接切換至此訊號源，請改用遙控器訊號源鍵", Toast.LENGTH_LONG).show()
        }
    }

    private fun launchFirstAvailable(
        context: Context,
        packages: List<String>,
        keywordFallback: String? = null
    ): Boolean {
        val pm = context.packageManager
        for (pkg in packages) {
            val intent = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(intent) }.isSuccess) {
                    return true
                }
            }
        }
        if (keywordFallback != null) {
            val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            val match = installed.firstOrNull { app ->
                val label = pm.getApplicationLabel(app).toString()
                app.packageName.contains(keywordFallback, ignoreCase = true) ||
                    label.contains(keywordFallback, ignoreCase = true)
            }
            if (match != null) {
                val intent = pm.getLeanbackLaunchIntentForPackage(match.packageName)
                    ?: pm.getLaunchIntentForPackage(match.packageName)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (runCatching { context.startActivity(intent) }.isSuccess) {
                        return true
                    }
                }
            }
        }
        return false
    }

    fun showMessageDetailDialog(context: Context, message: FamilyMessage, repository: BoardRepository, onDelete: (() -> Unit)? = null) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_message_detail, null)
        val tvMeta = view.findViewById<TextView>(R.id.tvDetailMeta)
        val tvText = view.findViewById<TextView>(R.id.tvDetailText)
        val ivImage = view.findViewById<ImageView>(R.id.ivDetailImage)

        val pinPrefix = if (message.pinned) "📌 置頂 · " else ""
        tvMeta.text = pinPrefix + (if (message.author.isNotBlank()) message.author + " · " else "") + TimeFormatters.formatIsoShort(message.createdAt)

        if (message.text.isNotBlank()) {
            tvText.visibility = View.VISIBLE
            tvText.text = message.text
        } else {
            tvText.visibility = View.GONE
        }

        val imageUrl = repository.resolveImageUrl(message.image)
        if (imageUrl.isNotBlank()) {
            ivImage.visibility = View.VISIBLE
            ivImage.load(imageUrl, getImageLoader(context))
        } else {
            ivImage.visibility = View.GONE
        }

        val builder = AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton("關閉", null)
        if (onDelete != null) {
            builder.setNegativeButton("🗑 刪除") { _, _ -> onDelete() }
        }
        builder.show()
    }
}
