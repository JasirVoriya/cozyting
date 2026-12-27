package com.cozyting.app.capture.shell

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Process
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 在特权 Helper 进程（`uid=2000` / `uid=0`）中安全探测当前处于活跃媒体播放态的客户端 UID 列表。
 *
 * 设计与容错原则：
 * 1. 通过反射读取 `AudioPlaybackConfiguration` 隐藏/系统成员（`getClientUid`、`getPlayerState` / `isActive`），
 *    适配 Android 10–17（SDK 29–37）及各 OEM ROM 差异，并保持 `minSdk = 29` 下 Android Lint `NewApi` 零告警；
 * 2. 严格仅收集 `usage == AudioAttributes.USAGE_MEDIA` 且处于 `PLAYER_STATE_STARTED` 的去重正数 UID，
 *    排除 `uid <= 0` 与自身进程 UID（及额外排除集合）；
 * 3. 任何反射异常、隐藏 API 拦截、权限异常或 ROM 异构返回值一律静默降级为空列表，绝不干扰心跳或 PCM 采集链路。
 */
internal object AudioPlaybackUidProbe {
    internal const val DEFAULT_PLAYER_STATE_STARTED = 2
    internal const val MAX_REPORTED_UIDS = 64

    private data class ConfigAccessors(
        val getAudioAttributes: Method?,
        val getClientUid: Method?,
        val getPlayerState: Method?,
        val isActive: Method?,
    )

    private val accessorCache = ConcurrentHashMap<Class<*>, ConfigAccessors>()
    private val usageMethodCache = ConcurrentHashMap<Class<*>, Method?>()

    @Volatile
    private var cachedPlayerStateStarted: Int? = null

    fun probeActiveMediaUids(
        context: Context,
        excludedUids: Set<Int> = emptySet(),
    ): List<Int> = runCatching {
        AudioPolicyReflector.ensureHiddenApiBypass()
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        val configs = audioManager.activePlaybackConfigurations ?: return emptyList()
        if (configs.isEmpty()) return emptyList()
        val selfUid = runCatching { Process.myUid() }.getOrDefault(-1)
        val effectiveExcluded = if (selfUid > 0) excludedUids + selfUid else excludedUids
        extractActiveMediaUidsFromConfigs(
            configs = configs,
            excludedUids = effectiveExcluded,
            startedStateValue = resolvePlayerStateStarted(),
        )
    }.getOrDefault(emptyList())

    internal fun resolvePlayerStateStarted(): Int {
        cachedPlayerStateStarted?.let { return it }
        val resolved = runCatching {
            val field = AudioPlaybackConfiguration::class.java.getDeclaredField("PLAYER_STATE_STARTED")
            field.isAccessible = true
            field.getInt(null)
        }.getOrElse {
            runCatching {
                AudioPlaybackConfiguration::class.java.getField("PLAYER_STATE_STARTED").getInt(null)
            }.getOrDefault(DEFAULT_PLAYER_STATE_STARTED)
        }
        cachedPlayerStateStarted = resolved
        return resolved
    }

    internal fun extractActiveMediaUidsFromConfigs(
        configs: Iterable<Any?>,
        excludedUids: Set<Int> = emptySet(),
        startedStateValue: Int = DEFAULT_PLAYER_STATE_STARTED,
    ): List<Int> {
        val uids = HashSet<Int>()
        for (cfg in configs) {
            if (cfg == null) continue
            runCatching {
                val accessors = accessorsFor(cfg.javaClass)
                val usage = extractUsage(cfg, accessors) ?: return@runCatching
                if (usage != AudioAttributes.USAGE_MEDIA) return@runCatching

                if (!isConfigStarted(cfg, accessors, startedStateValue)) return@runCatching

                val uid = extractClientUid(cfg, accessors) ?: return@runCatching
                if (uid > 0 && uid !in excludedUids) {
                    uids.add(uid)
                }
            }
        }
        if (uids.isEmpty()) return emptyList()
        return uids.sorted().take(MAX_REPORTED_UIDS)
    }

    private fun accessorsFor(clazz: Class<*>): ConfigAccessors =
        accessorCache.computeIfAbsent(clazz) { c ->
            ConfigAccessors(
                getAudioAttributes = findZeroArgMethod(c, "getAudioAttributes"),
                getClientUid = findZeroArgMethod(c, "getClientUid"),
                getPlayerState = findZeroArgMethod(c, "getPlayerState"),
                isActive = findZeroArgMethod(c, "isActive"),
            )
        }

    private fun findZeroArgMethod(clazz: Class<*>, name: String): Method? {
        val publicMethod = runCatching { clazz.getMethod(name) }.getOrNull()
        if (publicMethod != null) {
            runCatching { publicMethod.isAccessible = true }
            return publicMethod
        }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val declared = runCatching { current.getDeclaredMethod(name) }.getOrNull()
            if (declared != null) {
                runCatching { declared.isAccessible = true }
                return declared
            }
            current = current.superclass
        }
        return null
    }

    private fun extractUsage(cfg: Any, accessors: ConfigAccessors): Int? {
        if (cfg is AudioPlaybackConfiguration) {
            return runCatching { cfg.audioAttributes?.usage }.getOrNull()
        }
        val attrs = accessors.getAudioAttributes?.invoke(cfg) ?: return null
        if (attrs is AudioAttributes) {
            return runCatching { attrs.usage }.getOrNull()
        }
        val usageMethod = usageMethodCache.computeIfAbsent(attrs.javaClass) { c ->
            findZeroArgMethod(c, "getUsage")
        } ?: return null
        return (usageMethod.invoke(attrs) as? Number)?.toInt()
    }

    private fun isConfigStarted(
        cfg: Any,
        accessors: ConfigAccessors,
        startedStateValue: Int,
    ): Boolean {
        val stateMethod = accessors.getPlayerState
        if (stateMethod != null) {
            val state = (stateMethod.invoke(cfg) as? Number)?.toInt()
            if (state != null) {
                return state == startedStateValue
            }
        }
        val activeMethod = accessors.isActive
        if (activeMethod != null) {
            return (activeMethod.invoke(cfg) as? Boolean) == true
        }
        return false
    }

    private fun extractClientUid(cfg: Any, accessors: ConfigAccessors): Int? {
        val uidMethod = accessors.getClientUid ?: return null
        return (uidMethod.invoke(cfg) as? Number)?.toInt()
    }
}
