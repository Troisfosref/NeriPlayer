package moe.ouom.neriplayer.ui.screen.tab.settings.auth

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.ouom.neriplayer.common.R as CoreCommonR
import moe.ouom.neriplayer.core.di.AppContainer
import moe.ouom.neriplayer.platform.qqmusic.api.QQMusicException
import moe.ouom.neriplayer.platform.qqmusic.auth.QQMusicAccountRepository
import moe.ouom.neriplayer.platform.qqmusic.auth.QQMusicSmsChallenge
import moe.ouom.neriplayer.platform.qqmusic.auth.QQMusicQrLogin
import moe.ouom.neriplayer.platform.qqmusic.auth.QQMusicQrSession
import moe.ouom.neriplayer.platform.qqmusic.auth.QQMusicQrStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QQMusicAccountDialog(onDismiss: () -> Unit) {
    val accounts = AppContainer.qqMusicAccounts
    val account by accounts.state.collectAsState()
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val login = remember { QQMusicQrLogin(AppContainer.sharedOkHttpClient) }
    var session by remember { mutableStateOf<QQMusicQrSession?>(null) }
    var status by remember { mutableStateOf(QQMusicQrStatus.WAITING_SCAN) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var errorCode by remember { mutableStateOf<String?>(null) }
    var rawCookie by remember { mutableStateOf("") }
    var creating by remember { mutableIntStateOf(0) }
    var smsMode by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        try {
            accounts.load()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = CoreCommonR.string.qq_music_storage_failed }
    }
    LaunchedEffect(creating, account.signedIn, smsMode) {
        if (account.signedIn || smsMode) {
            session = null
            return@LaunchedEffect
        }
        busy = true
        error = null
        errorCode = null
        session = null
        try {
            session = login.create()
            status = QQMusicQrStatus.WAITING_SCAN
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = CoreCommonR.string.qq_music_request_failed }
        finally { busy = false }
    }
    LaunchedEffect(session, account.signedIn, smsMode) {
        val qr = session ?: return@LaunchedEffect
        if (account.signedIn || smsMode) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(1500)
                try {
                    val result = login.poll(qr)
                    status = result.status
                    if (result.status == QQMusicQrStatus.SUCCESS) {
                        accounts.save(requireNotNull(result.cookie))
                        session = null
                        onDismiss()
                        break
                    }
                    if (result.status == QQMusicQrStatus.EXPIRED || result.status == QQMusicQrStatus.CANCELLED) break
                    error = null
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: QQMusicException) {
                    error = qqMusicErrorResource(failure)
                    errorCode = failure.diagnosticCode
                    break
                } catch (_: Exception) {
                    error = CoreCommonR.string.qq_music_request_failed
                    break
                }
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(CoreCommonR.string.settings_qq_music), style = MaterialTheme.typography.headlineSmall)
            if (smsMode) {
                QQMusicSmsForm(accounts, onDismiss)
            } else if (account.signedIn) {
                Text(stringResource(CoreCommonR.string.settings_account_authorization_saved))
                TextButton(onClick = {
                    scope.launch {
                        try { accounts.clear() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = CoreCommonR.string.qq_music_storage_failed }
                    }
                }) { Text(stringResource(CoreCommonR.string.settings_saved_cookie_logout)) }
            } else {
                if (busy) CircularProgressIndicator()
                val bitmap = remember(session) { session?.image?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
                bitmap?.let { Image(it, stringResource(CoreCommonR.string.qq_music_scan_hint), Modifier.size(216.dp)) }
                Text(stringResource(when (status) {
                    QQMusicQrStatus.WAITING_CONFIRM -> CoreCommonR.string.qq_music_confirm_hint
                    QQMusicQrStatus.EXPIRED, QQMusicQrStatus.CANCELLED -> CoreCommonR.string.qq_music_qr_expired
                    else -> CoreCommonR.string.qq_music_scan_hint
                }))
                TextButton(onClick = { creating++ }, enabled = !busy) {
                    Text(stringResource(CoreCommonR.string.qq_music_refresh_qr))
                }
                OutlinedTextField(value = rawCookie, onValueChange = { rawCookie = it },
                    label = { Text(stringResource(CoreCommonR.string.qq_music_cookie_hint)) },
                    modifier = Modifier.fillMaxWidth(), maxLines = 4,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                TextButton(onClick = {
                    scope.launch {
                        errorCode = null
                        try { accounts.save(rawCookie); rawCookie = ""; onDismiss() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: IllegalArgumentException) { error = CoreCommonR.string.qq_music_cookie_invalid }
                        catch (_: Exception) { error = CoreCommonR.string.qq_music_storage_failed }
                    }
                }, enabled = rawCookie.isNotBlank()) { Text(stringResource(CoreCommonR.string.qq_music_import_cookie)) }
            }
            TextButton(onClick = {
                error = null
                errorCode = null
                smsMode = !smsMode
            }) {
                Text(stringResource(if (smsMode) CoreCommonR.string.action_back else CoreCommonR.string.qq_music_sms_login))
            }
            error?.takeUnless { smsMode }?.let { Text(stringResource(it) + errorCode?.let { code -> " ($code)" }.orEmpty(), color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = onDismiss) { Text(stringResource(CoreCommonR.string.action_close)) }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun QQMusicSmsForm(accounts: QQMusicAccountRepository, onSuccess: () -> Unit) {
    val scope = rememberCoroutineScope()
    var areaCode by remember { mutableStateOf("86") }
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var challenge by remember { mutableStateOf<QQMusicSmsChallenge?>(null) }
    var busy by remember { mutableStateOf(false) }
    var resendAt by remember { mutableLongStateOf(0L) }
    var secondsLeft by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(resendAt) {
        while (true) {
            val remaining = resendAt - android.os.SystemClock.elapsedRealtime()
            secondsLeft = ((remaining.coerceAtLeast(0L) + 999L) / 1000L).toInt()
            if (remaining <= 0) break
            delay(minOf(1000L, remaining))
        }
    }
    fun invalidateCode() {
        challenge = null
        code = ""
        error = null
    }
    fun submit(send: Boolean) {
        busy = true
        error = null
        scope.launch {
            try {
                if (send) {
                    challenge = accounts.sendSms(phone, areaCode)
                    code = ""
                    resendAt = android.os.SystemClock.elapsedRealtime() + 60_000L
                    secondsLeft = 60
                } else {
                    accounts.signInWithSms(requireNotNull(challenge), code)
                    onSuccess()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: QQMusicException) {
                error = when (failure.diagnosticCode) {
                    "20271" -> CoreCommonR.string.qq_music_sms_bad_code
                    "1000", "104400", "104401" -> CoreCommonR.string.qq_music_sms_expired
                    "100001", "104604" -> CoreCommonR.string.qq_music_sms_rate_limit
                    else -> qqMusicErrorResource(failure)
                }
                if (failure.diagnosticCode in setOf("1000", "104400", "104401")) {
                    challenge = null
                    code = ""
                }
            } catch (_: Exception) {
                error = CoreCommonR.string.qq_music_request_failed
            } finally {
                busy = false
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = areaCode, onValueChange = { areaCode = it.filter { ch -> ch in '0'..'9' }.take(4); invalidateCode() },
            label = { Text(stringResource(CoreCommonR.string.qq_music_sms_area)) },
            modifier = Modifier.weight(0.36f), singleLine = true, enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        OutlinedTextField(
            value = phone, onValueChange = { phone = it.filter { ch -> ch in '0'..'9' }.take(20); invalidateCode() },
            label = { Text(stringResource(CoreCommonR.string.qq_music_sms_phone)) },
            modifier = Modifier.weight(0.64f), singleLine = true, enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone)
        )
    }
    OutlinedTextField(
        value = code, onValueChange = { code = it.filter { ch -> ch in '0'..'9' }.take(10) },
        label = { Text(stringResource(CoreCommonR.string.qq_music_sms_code)) },
        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy && challenge != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { submit(true) }, enabled = !busy && secondsLeft == 0 && phone.length >= 6 && areaCode.isNotEmpty()) {
            Text(if (secondsLeft == 0) stringResource(CoreCommonR.string.qq_music_sms_send)
                else stringResource(CoreCommonR.string.qq_music_sms_resend, secondsLeft))
        }
        Button(onClick = { submit(false) }, enabled = !busy && challenge != null && code.length >= 4) {
            Text(stringResource(CoreCommonR.string.qq_music_sms_login))
        }
    }
    if (busy) CircularProgressIndicator(Modifier.size(24.dp))
    error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
}

internal fun qqMusicErrorResource(error: QQMusicException): Int = when (error.kind) {
    QQMusicException.Kind.LOGIN_REQUIRED -> CoreCommonR.string.qq_music_login_required
    QQMusicException.Kind.NO_PLAY_URL -> CoreCommonR.string.qq_music_unavailable
    QQMusicException.Kind.VERIFICATION_REQUIRED -> CoreCommonR.string.qq_music_verification_required
    QQMusicException.Kind.REQUEST_FAILED -> CoreCommonR.string.qq_music_request_failed
}
