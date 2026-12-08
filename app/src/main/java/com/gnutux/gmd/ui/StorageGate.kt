package com.gnutux.gmd.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import com.gnutux.gmd.R

/**
 * بوّابةُ إذنِ الكتابةِ قبلَ أندرويد 10.
 *
 * هناك لا MediaStore بمساراتٍ نسبيّة، فالحفظُ في `Movies/GMD` كتابةٌ مباشرةٌ في
 * الذاكرةِ العامّةِ تحتاجُ `WRITE_EXTERNAL_STORAGE` — وكانَ الإذنُ مُعلَناً ولا يُطلَبُ،
 * فيُنزَّلُ المقطعُ كاملاً ثمّ يسقطُ حفظُه. فيُطلَبُ قبلَ البدءِ لا بعدَ التنزيل.
 * ومن أندرويد 10 فما فوق تمرُّ البوّابةُ رأساً بلا سؤال.
 */
@Composable
fun rememberStorageGate(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    val denied = stringResource(R.string.storage_permission_needed)
    val pending = remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pending.value
        pending.value = null
        if (granted) action?.invoke()
        else Toast.makeText(context, denied, Toast.LENGTH_LONG).show()
    }
    return remember(launcher, denied) {
        { action ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                action()
            } else {
                pending.value = action
                launcher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }
}
