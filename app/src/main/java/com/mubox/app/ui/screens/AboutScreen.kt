package com.mubox.app.ui.screens

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.R
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.SettingItem
import com.mubox.app.ui.components.SettingSwitchItem
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor
import com.mubox.app.utils.AppUpdateChecker
import com.mubox.app.utils.UpdateCheckResult
import com.mubox.app.utils.UpdateUiEvents
import com.mubox.app.utils.VersionInfo
import com.mubox.app.viewmodel.SettingsViewModel
import kotlinx.coroutines.launch

/**
 * 关于应用页（原抽屉 AboutDialog + 「检查更新 / 自动检查更新」移入此处）。
 * 版本号与内核版本的取法照抄 AboutDialog；检查更新逻辑照抄抽屉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    navController: NavController,
    settingsViewModel: SettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val githubUrl = "https://github.com/smallmu1022-pixel/MuBox-Slim"

    val appVersion = remember { VersionInfo.getAppVersionName(context) }

    val kernelLoadingMsg = stringResource(R.string.about_kernel_loading)
    val kernelBuiltinMsg = stringResource(R.string.about_kernel_builtin)
    var singBoxVersion by remember { mutableStateOf(kernelLoadingMsg) }
    LaunchedEffect(Unit) {
        singBoxVersion = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                com.mubox.app.core.SingBoxCore.ensureLibboxSetup(context)
                val version = io.nekohasekai.libbox.Libbox.version()

                when {
                    version.isNullOrBlank() -> kernelBuiltinMsg
                    version.equals("unknown", ignoreCase = true) -> kernelBuiltinMsg
                    else -> version
                }
            } catch (t: Throwable) {
                // 原 AboutDialog 此处是一串已损坏的乱码字面量，改用内置文案
                kernelBuiltinMsg
            }
        }
    }

    FloatingPageLayout(
        title = stringResource(R.string.settings_about_app),
        onBack = { navController.popBackStack() }
    ) { contentTopPadding ->
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = liquidGlassTopAppBarContainerColor(MaterialTheme.colorScheme.background)
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(
                        start = 16.dp,
                        top = contentTopPadding + 16.dp,
                        end = 16.dp,
                        bottom = 16.dp
                    )
                    .navigationBarsPadding()
            ) {
                StandardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.about_version, appVersion),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.about_kernel_version, singBoxVersion),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.about_based_on),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                StandardCard(modifier = Modifier.fillMaxWidth()) {
                    SettingItem(
                        title = stringResource(R.string.about_address),
                        value = "MuBoxForAndroid",
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, githubUrl.toUri()))
                            }
                        }
                    )
                    SettingItem(
                        title = stringResource(R.string.settings_check_update),
                        onClick = {
                            scope.launch {
                                when (val result = AppUpdateChecker.check(context)) {
                                    is UpdateCheckResult.UpdateAvailable ->
                                        UpdateUiEvents.post(result)
                                    is UpdateCheckResult.UpToDate ->
                                        Toast.makeText(context, "已是最新版本", Toast.LENGTH_SHORT).show()
                                    is UpdateCheckResult.Error ->
                                        Toast.makeText(context, "检查失败：${result.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    )
                    SettingSwitchItem(
                        title = stringResource(R.string.settings_auto_check_update),
                        checked = settings.autoCheckUpdate,
                        onCheckedChange = { settingsViewModel.setAutoCheckUpdate(it) }
                    )
                }
            }
        }
    }
}
