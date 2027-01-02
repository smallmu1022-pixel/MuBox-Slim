package com.mubox.app.repository.store

import android.content.Context
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.mubox.app.database.AppDatabase
import com.mubox.app.database.entity.SettingsEntity
import com.mubox.app.model.AppGroup
import com.mubox.app.model.AppInfo
import com.mubox.app.model.AppSettings
import com.mubox.app.model.AppThemeStyle
import com.mubox.app.model.LatencyTestMethod
import com.mubox.app.model.RuleSetOutboundMode
import com.mubox.app.model.RoutingMode
import com.mubox.app.model.TrafficCaptureMode
import com.mubox.app.repository.normalizeExclusiveAppAssignments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SettingsStore private constructor(context: Context) {
    companion object {
        private const val TAG = "SettingsStore"
        private const val AUTO_ROUTE_MIGRATION_VERSION = 6
        private const val FAKE_IP_RANGE_MIGRATION_VERSION = 7
        private const val NETWORK_AUTO_SWITCH_MIGRATION_VERSION = 8
        private const val APP_THEME_STYLE_MIGRATION_VERSION = 9
        private const val LOCAL_DNS_IP_DOH_MIGRATION_VERSION = 10
        private const val TRAFFIC_CAPTURE_MODE_MIGRATION_VERSION = 13
        private const val FAKE_DNS_DISABLE_MIGRATION_VERSION = 14
        private const val REMOTE_DNS_FALLBACK_MIGRATION_VERSION = 15
        private const val DEFAULT_RULE_SETS_BOOTSTRAP_MIGRATION_VERSION = 16
        private const val DNS_TIMEOUT_DEFAULT_MIGRATION_VERSION = 17
        private const val LEGACY_DEFAULT_FAKE_IP_RANGE = "198.18.0.0/15"

        @Volatile
        private var INSTANCE: SettingsStore? = null

        fun getInstance(context: Context): SettingsStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SettingsStore(context.applicationContext).also { INSTANCE = it }
            }
        }

        /**
         * 跨进程刷新判定：DB 现值与本进程上次确认的落盘值不同，
         * 且本进程未处于加载失败保护状态时，才换基底。
         * 未知（null）按“可能已变”处理，宁可多读一次不回滚。
         */
        internal fun shouldRefreshFromDatabase(
            loadFailed: Boolean,
            lastKnownPersistedJson: String?,
            databaseJson: String?
        ): Boolean {
            if (loadFailed || databaseJson == null) return false
            return databaseJson != lastKnownPersistedJson
        }

        @Suppress("CognitiveComplexMethod", "CyclomaticComplexMethod")
        internal fun migrateSettings(version: Int, settings: AppSettings): AppSettings {
            // Full Gson null/zero recovery first (shared with backup import):
            // any enum/String/List field missing from an old row reads as
            // null, any missing numeric as 0. Explicit saved choices remain
            // unchanged; version-gated migrations below still own the
            // Boolean/default changes that need a stored version.
            var result = settings.normalized()
            result = normalizeLatencyTestMethod(result)
            result = normalizeRoutingMode(result)
            result = migrateEarlySettings(version, result)
            result = migrateRoutingAndDnsSettings(version, result)
            result = migrateFakeIpRange(version, result)
            result = migrateFakeDnsDisabled(version, result)
            result = migrateNetworkAutoSwitch(version, result)
            result = migrateAppThemeStyle(version, result)
            result = migrateLocalDnsIpDoh(version, result)
            result = migrateRemoteDnsFallback(version, result)
            result = migrateDefaultRuleSetsBootstrap(version, result)
            result = recoverLatencyTestUrl(result)
            result = migrateTrafficCaptureMode(version, result)
            val perAppPolicyRevision: Long? = runCatching { result.perAppPolicyRevision }.getOrNull()
            result = result.copy(perAppPolicyRevision = perAppPolicyRevision?.coerceAtLeast(0L) ?: 0L)
            return normalizeExclusiveAppAssignments(migrateLegacyAppRules(result))
        }

        private fun migrateEarlySettings(version: Int, settings: AppSettings): AppSettings {
            var result = settings
            if (version < 2) {
                result = result.copy(tunMtuAuto = true)
            }
            if (version < 3) {
                result = migrateLegacyDnsDefaults(result)
            }
            if (version < 4 && result.localDns.equals(AppSettings.LEGACY_LOCAL_DNS, ignoreCase = true)) {
                result = result.copy(localDns = AppSettings.DEFAULT_LOCAL_DNS)
                Log.i(TAG, "Migrating legacy localDns to '${AppSettings.DEFAULT_LOCAL_DNS}'")
            }
            return result
        }

        private fun migrateLegacyDnsDefaults(settings: AppSettings): AppSettings {
            val oldLocalDefaults = listOf(
                "https://dns.alidns.com/dns-query",
                "https://1.1.1.1/dns-query",
                "223.5.5.5",
                ""
            )
            val oldRemoteDefaults = listOf(
                "https://dns.google/dns-query",
                "https://1.1.1.1/dns-query",
                "8.8.8.8",
                "1.1.1.1",
                ""
            )

            var newLocal = settings.localDns
            var newRemote = settings.remoteDns

            if (settings.localDns in oldLocalDefaults) {
                newLocal = AppSettings.DEFAULT_LOCAL_DNS
                Log.i(TAG, "Migrating localDns from '${settings.localDns}' to '$newLocal'")
            }
            if (settings.remoteDns in oldRemoteDefaults) {
                newRemote = AppSettings.DEFAULT_REMOTE_DNS
                Log.i(TAG, "Migrating remoteDns from '${settings.remoteDns}' to '$newRemote'")
            }

            return settings.copy(localDns = newLocal, remoteDns = newRemote)
        }

        private fun migrateRoutingAndDnsSettings(version: Int, settings: AppSettings): AppSettings {
            var result = settings
            if (version < 5) {
                result = result.copy(
                    appRules = result.appRules.map { rule ->
                        if (rule.outboundMode != null) rule else rule.copy(outboundMode = RuleSetOutboundMode.PROXY)
                    },
                    appGroups = result.appGroups.map { group ->
                        if (group.outboundMode != null) group else group.copy(outboundMode = RuleSetOutboundMode.PROXY)
                    }
                )
            }
            if (version < AUTO_ROUTE_MIGRATION_VERSION && result.strictRoute && !result.autoRoute) {
                result = result.copy(autoRoute = true)
                Log.i(TAG, "Migrating legacy tun settings to enable autoRoute when strictRoute is enabled")
            }
            return result
        }

        private fun migrateLocalDnsIpDoh(version: Int, settings: AppSettings): AppSettings {
            if (
                version < LOCAL_DNS_IP_DOH_MIGRATION_VERSION &&
                settings.localDns.equals(AppSettings.LEGACY_DOMAIN_LOCAL_DNS, ignoreCase = true)
            ) {
                Log.i(TAG, "Migrating domain localDns to '${AppSettings.DEFAULT_LOCAL_DNS}'")
                return settings.copy(localDns = AppSettings.DEFAULT_LOCAL_DNS)
            }
            return settings
        }

        /**
         * L2: pre-L2 records predate the three remote-DNS fields, and plain Gson
         * does not apply Kotlin defaults to missing keys — a missing Boolean
         * reads as false, a missing Int as 0, a missing String as null. The
         * version gate is what lets a missing Boolean mean "true" here: records
         * below v15 never had the field, so the intended default applies; records
         * at/after v15 were written with the fields present, so an explicit
         * false / custom URL / custom timeout is respected as-is. Missing and
         * explicitly-false are indistinguishable without the version, which is
         * why this must stay version-gated and must NOT be an unconditional
         * normalization (that would re-enable a user's explicit opt-out on
         * every load). Backup import has no version to consult, so it leaves
         * the Boolean as imported; see SettingsRepository.buildImportedSettings.
         */
        private fun migrateRemoteDnsFallback(version: Int, settings: AppSettings): AppSettings {
            var result = settings
            // v17: L2 DNS timeout default 5s -> 10s. Rows at v15/v16 stored the
            // old 5s default (no UI existed to pick a timeout before this
            // round, so a stored 5 is the old default, not an explicit user
            // choice). This must run before the v15 early return below,
            // because v15/v16 rows already passed that gate.
            if (version < DNS_TIMEOUT_DEFAULT_MIGRATION_VERSION && result.dnsQueryTimeoutSec == 5) {
                Log.i(TAG, "Migrating DNS query timeout default 5s -> 10s")
                result = result.copy(dnsQueryTimeoutSec = 10)
            }
            if (version >= REMOTE_DNS_FALLBACK_MIGRATION_VERSION) return result
            val fallbackUrl: String? = runCatching { result.remoteDnsFallbackUrl }.getOrNull()
            val normalizedTimeout = if (result.dnsQueryTimeoutSec <= 0) {
                10
            } else {
                result.dnsQueryTimeoutSec.coerceIn(3, 10)
            }
            Log.i(TAG, "Migrating remote DNS fallback settings to L2 defaults")
            return result.copy(
                remoteDnsFallbackEnabled = true,
                remoteDnsFallbackUrl = fallbackUrl?.trim()?.takeIf { it.isNotBlank() }
                    ?: AppSettings.DEFAULT_REMOTE_DNS_FALLBACK,
                dnsQueryTimeoutSec = normalizedTimeout
            )
        }

        /**
         * v16: default rule set bootstrap marker. Two parts:
         * (1) Gson reads a missing Set field as null (it bypasses Kotlin
         * defaults), so normalize a null marker to emptySet() on every load
         * — otherwise the first bootstrap read would see null.
         * (2) Version-gated claim for existing rows only: records below v16
         * predate the marker, so their rule sets are the user's own (or the
         * old all-disabled seeds the user may already have enabled by hand).
         * Claim all five tags so the startup bootstrap never touches them.
         * New installs have no stored row, so they keep the empty set and
         * the bootstrap runs for them. The tag list must match
         * SettingsRepository.getDefaultRuleSets().
         */
        private fun migrateDefaultRuleSetsBootstrap(version: Int, settings: AppSettings): AppSettings {
            val tags: Set<String>? = settings.defaultRuleSetsBootstrappedTags
            var result = settings
            if (tags == null) {
                Log.i(TAG, "Recovering missing defaultRuleSetsBootstrappedTags to empty")
                result = settings.copy(defaultRuleSetsBootstrappedTags = emptySet())
            }
            if (version >= DEFAULT_RULE_SETS_BOOTSTRAP_MIGRATION_VERSION) return result
            Log.i(TAG, "Claiming default rule sets as bootstrapped for pre-v16 settings")
            return result.copy(
                defaultRuleSetsBootstrappedTags = setOf(
                    "geosite-cn",
                    "geoip-cn",
                    "geosite-geolocation-!cn",
                    "geosite-category-ads-all",
                    "geosite-private"
                )
            )
        }

        private fun migrateTrafficCaptureMode(version: Int, settings: AppSettings): AppSettings {
            val storedMode = runCatching { settings.trafficCaptureMode }.getOrNull()
            val resolvedMode = when {
                storedMode == TrafficCaptureMode.ROOT_TRANSPARENT -> TrafficCaptureMode.ROOT_TRANSPARENT
                storedMode == TrafficCaptureMode.PROXY_ONLY -> TrafficCaptureMode.PROXY_ONLY
                settings.tunEnabled -> TrafficCaptureMode.VPN
                else -> TrafficCaptureMode.PROXY_ONLY
            }
            val legacyTunEnabled = resolvedMode == TrafficCaptureMode.VPN
            if (
                version >= TRAFFIC_CAPTURE_MODE_MIGRATION_VERSION &&
                storedMode == resolvedMode &&
                settings.tunEnabled == legacyTunEnabled
            ) {
                return settings
            }
            Log.i(TAG, "Migrating traffic capture mode to $resolvedMode")
            return settings.copy(
                trafficCaptureMode = resolvedMode,
                tunEnabled = legacyTunEnabled
            )
        }

        private fun migrateLegacyAppRules(settings: AppSettings): AppSettings {
            if (settings.appRules.isEmpty()) return settings

            val assignedPackages = settings.appGroups
                .flatMapTo(mutableSetOf()) { group -> group.apps.map { it.packageName.trim() } }
            val migratedGroups = settings.appRules
                .asReversed()
                .mapNotNull { rule ->
                    val packageName = rule.packageName.trim()
                    if (packageName.isEmpty() || !assignedPackages.add(packageName)) return@mapNotNull null
                    val appName = rule.appName.ifBlank { packageName }
                    AppGroup(
                        id = "legacy-rule-${rule.id}",
                        name = appName,
                        apps = listOf(AppInfo(packageName = packageName, appName = appName)),
                        outboundMode = rule.outboundMode ?: RuleSetOutboundMode.PROXY,
                        outboundValue = rule.outboundValue,
                        enabled = rule.enabled
                    )
                }
                .asReversed()

            Log.i(TAG, "Migrated ${settings.appRules.size} legacy app rules into app groups")
            return settings.copy(appRules = emptyList(), appGroups = migratedGroups + settings.appGroups)
        }

        private fun normalizeLatencyTestMethod(settings: AppSettings): AppSettings {
            val current: LatencyTestMethod? = settings.latencyTestMethod
            if (current == null) {
                Log.w(TAG, "Recovering missing latency test method to AUTO")
                return settings.copy(latencyTestMethod = LatencyTestMethod.AUTO)
            }
            val normalized = current.normalized()
            if (normalized == current) return settings
            Log.i(TAG, "Normalized legacy latency test method $current -> $normalized")
            return settings.copy(latencyTestMethod = normalized)
        }

        private fun normalizeRoutingMode(settings: AppSettings): AppSettings {
            // Gson reads an enum value removed in a later version as null; a plain
            // read of the field is safe, but any `when` on it would crash, so
            // recover here first.
            val current: RoutingMode? = runCatching { settings.routingMode }.getOrNull()
            if (current != null) return settings
            Log.w(TAG, "Recovering missing routing mode to RULE")
            return settings.copy(routingMode = RoutingMode.RULE)
        }

        private fun recoverLatencyTestUrl(settings: AppSettings): AppSettings {
            val latencyTestUrl = AppSettings.validateLatencyTestUrl(settings.latencyTestUrl)
            if (latencyTestUrl == null) {
                Log.w(TAG, "Recovering invalid latency test URL to the official sing-box default")
            }
            return settings.copy(latencyTestUrl = latencyTestUrl ?: AppSettings.DEFAULT_LATENCY_TEST_URL)
        }

        private fun migrateFakeIpRange(version: Int, settings: AppSettings): AppSettings {
            val fakeIpRange = settings.fakeIpRange.orEmpty().trim()
            if (fakeIpRange.isEmpty()) {
                Log.i(TAG, "Recovering empty fakeIpRange to '${AppSettings.DEFAULT_FAKE_IP_RANGE}'")
                return settings.copy(fakeIpRange = AppSettings.DEFAULT_FAKE_IP_RANGE)
            }
            if (
                version >= FAKE_IP_RANGE_MIGRATION_VERSION ||
                fakeIpRange != LEGACY_DEFAULT_FAKE_IP_RANGE
            ) {
                return settings
            }

            Log.i(TAG, "Migrating legacy fakeIpRange to '${AppSettings.DEFAULT_FAKE_IP_RANGE}'")
            return settings.copy(fakeIpRange = AppSettings.DEFAULT_FAKE_IP_RANGE)
        }

        private fun migrateFakeDnsDisabled(version: Int, settings: AppSettings): AppSettings {
            if (version >= FAKE_DNS_DISABLE_MIGRATION_VERSION || !settings.fakeDnsEnabled) {
                return settings
            }
            Log.i(TAG, "Migrating fakeDnsEnabled to false; Fake DNS is permanently disabled")
            return settings.copy(fakeDnsEnabled = false)
        }

        private fun migrateNetworkAutoSwitch(version: Int, settings: AppSettings): AppSettings {
            val trustedWifiSsids: String? = runCatching { settings.trustedWifiSsids }.getOrNull()
            if (version >= NETWORK_AUTO_SWITCH_MIGRATION_VERSION && trustedWifiSsids != null) {
                return settings
            }

            return settings.copy(trustedWifiSsids = trustedWifiSsids.orEmpty())
        }

        private fun migrateAppThemeStyle(version: Int, settings: AppSettings): AppSettings {
            val appThemeStyle: AppThemeStyle? = runCatching { settings.appThemeStyle }.getOrNull()
            if (version >= APP_THEME_STYLE_MIGRATION_VERSION && appThemeStyle == AppThemeStyle.DEFAULT) {
                return settings
            }

            return settings.copy(appThemeStyle = AppThemeStyle.DEFAULT)
        }

        internal fun shouldPersistMigratedSettings(
            version: Int,
            loaded: AppSettings,
            migrated: AppSettings
        ): Boolean {
            return version != SettingsEntity.CURRENT_VERSION || migrated != loaded
        }

        internal fun resolveSettingsAfterPersistence(
            previous: AppSettings,
            updated: AppSettings,
            persisted: Boolean
        ): AppSettings {
            return if (persisted) updated else previous
        }
    }

    private val appContext: Context = context.applicationContext
    private val database = AppDatabase.getInstance(context)
    private val settingsDao = database.settingsDao()

    private val gson: Gson = GsonBuilder()
        .serializeNulls()
        .create()

    private val writeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 加载失败（已有数据但解析异常）时禁止整份写回，避免默认值永久覆盖原设置
    @Volatile private var loadFailed: Boolean = false

    // 本进程最后一次确认的落盘 JSON。写前与 DB 现值比对：不一致说明
    // 另一进程（主进程/:bg）改过设置，必须以 DB 为基底再应用本次
    // 修改，否则整份读-改-写会回滚对方的修改（审计 P1-3）。
    @Volatile private var lastKnownPersistedJson: String? = null

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _ready = MutableStateFlow(false)

    /** 初始加载是否完成。ready 前 settings 是默认值占位，决策点须 awaitReady。 */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    suspend fun awaitReady() {
        _ready.first { it }
    }

    init {
        // 主线程创建时不 runBlocking 卡首帧：异步加载，写路径靠
        // writeMutex 排序等加载完成，不会拿默认值覆盖落盘设置。
        // 后台线程创建（:bg 服务路径）保持同步加载语义，启动决策
        // 读到的仍是真实设置，不因异步化读到默认值。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch {
                writeMutex.withLock {
                    loadSettings()
                    _ready.value = true
                }
            }
        } else {
            runBlocking(Dispatchers.IO) {
                writeMutex.withLock {
                    loadSettings()
                    _ready.value = true
                }
            }
        }
    }

    @Suppress("NestedBlockDepth")
    private suspend fun loadSettings() {
        try {
            val startTime = System.currentTimeMillis()

            val entity = settingsDao.getSettings()
            if (entity != null) {
                val loaded = gson.fromJson(entity.data, AppSettings::class.java)
                if (loaded != null) {
                    val migrated = migrateSettings(entity.version, loaded)
                    loadFailed = false
                    lastKnownPersistedJson = entity.data
                    _settings.value = migrated
                    if (shouldPersistMigratedSettings(entity.version, loaded, migrated)) {
                        saveSettingsLocked(migrated)
                    }
                    val elapsed = System.currentTimeMillis() - startTime
                    Log.i(TAG, "Settings loaded from Room in ${elapsed}ms")
                    return
                }
            }

            if (entity != null) {
                // 有数据但解析为 null：视为加载失败，备份原文且禁止写回覆盖
                loadFailed = true
                backupRawSettings(entity.data)
                Log.e(TAG, "Settings data present but unparsable; write-back disabled")
                return
            }
            loadFailed = false
            Log.i(TAG, "No existing settings, using defaults")
        } catch (e: Exception) {
            loadFailed = true
            Log.e(TAG, "Failed to load settings; write-back disabled", e)
        }
    }

    suspend fun updateSettingsAndWait(update: (AppSettings) -> AppSettings): Boolean {
        return updateSettingsLocked(update)
    }

    private suspend fun updateSettingsLocked(update: (AppSettings) -> AppSettings): Boolean {
        return writeMutex.withLock {
            // 跨进程 CAS 重试：写前刷新基底后，落盘用条件更新校验
            // 基底未被另一进程改动；冲突则以新基底重新应用 update，
            // 旧值永不覆盖新值。最多重试 3 次。
            var persisted = false
            var previousSettings = _settings.value
            var newSettings = previousSettings
            for (attempt in 1..3) {
                refreshFromDatabaseIfChangedLocked()
                previousSettings = _settings.value
                newSettings = normalizeExclusiveAppAssignments(
                    migrateLegacyAppRules(update(previousSettings))
                )
                _settings.value = newSettings
                when (saveSettingsCasLocked(newSettings)) {
                    CasResult.SAVED -> { persisted = true; break }
                    CasResult.CONFLICT -> continue
                    CasResult.FAILED -> { persisted = false; break }
                }
            }
            _settings.value = resolveSettingsAfterPersistence(previousSettings, newSettings, persisted)
            persisted
        }
    }

    private enum class CasResult { SAVED, CONFLICT, FAILED }

    private suspend fun saveSettingsCasLocked(settings: AppSettings): CasResult {
        if (loadFailed) return CasResult.FAILED
        return try {
            val json = gson.toJson(settings)
            val expected = lastKnownPersistedJson
            if (expected == null) {
                // 尚无落盘基底（首写）：走普通保存
                if (saveSettingsLocked(settings)) CasResult.SAVED else CasResult.FAILED
            } else {
                val rows = settingsDao.saveSettingsIfUnchanged(
                    version = SettingsEntity.CURRENT_VERSION,
                    data = json,
                    updatedAt = System.currentTimeMillis(),
                    expectedData = expected
                )
                if (rows > 0) {
                    lastKnownPersistedJson = json
                    CasResult.SAVED
                } else if (settingsDao.getSettings() == null) {
                    // 行被删：普通保存重建
                    if (saveSettingsLocked(settings)) CasResult.SAVED else CasResult.FAILED
                } else {
                    Log.w(TAG, "Settings CAS conflict, retrying on fresh base")
                    CasResult.CONFLICT
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save settings (CAS)", e)
            CasResult.FAILED
        }
    }

    private fun backupRawSettings(raw: String) {
        runCatching {
            java.io.File(appContext.filesDir, "settings_load_failed_backup.json").writeText(raw)
        }.onFailure { Log.e(TAG, "Failed to backup raw settings", it) }
    }

    private suspend fun saveSettingsLocked(settings: AppSettings): Boolean {
        if (loadFailed) {
            Log.e(TAG, "Refusing to overwrite settings after load failure")
            return false
        }
        try {
            val startTime = System.currentTimeMillis()
            val json = gson.toJson(settings)
            val entity = SettingsEntity(
                id = 1,
                version = SettingsEntity.CURRENT_VERSION,
                data = json,
                updatedAt = System.currentTimeMillis()
            )
            settingsDao.saveSettings(entity)
            lastKnownPersistedJson = json
            val elapsed = System.currentTimeMillis() - startTime
            Log.d(TAG, "Settings saved to Room in ${elapsed}ms")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save settings", e)
            return false
        }
    }

    fun getCurrentSettings(): AppSettings = _settings.value

    suspend fun reload() {
        // 与写入同一把锁：reload 的赋值不能与写回交错（审计 P1-3）
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                loadSettings()
            }
        }
    }

    /**
     * 写前跨进程刷新：DB 现值与本进程上次确认的落盘值不一致时，
     * 说明另一进程改过设置，先把内存基底换成 DB 现值。
     * 解析失败时不换基底（保持 loadFailed 保护语义）。
     * 调用方必须持有 writeMutex。
     */
    private suspend fun refreshFromDatabaseIfChangedLocked() {
        val entity = runCatching { settingsDao.getSettings() }.getOrNull() ?: return
        if (!shouldRefreshFromDatabase(loadFailed, lastKnownPersistedJson, entity.data)) return
        val loaded = runCatching {
            gson.fromJson(entity.data, AppSettings::class.java)
        }.getOrNull() ?: return
        _settings.value = migrateSettings(entity.version, loaded)
        lastKnownPersistedJson = entity.data
        Log.i(TAG, "Settings refreshed from database (changed by another process)")
    }

    suspend fun hasSettings(): Boolean = withContext(Dispatchers.IO) {
        settingsDao.hasSettings()
    }

}


