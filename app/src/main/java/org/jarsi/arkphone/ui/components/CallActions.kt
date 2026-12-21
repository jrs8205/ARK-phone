package org.jarsi.arkphone.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.ui.theme.CallGreen
import org.jarsi.arkphone.ui.theme.LocalCallRoutes
import org.jarsi.arkphone.ui.theme.arkCallIconTint
import org.jarsi.arkphone.ui.theme.callIconTint

@Composable
private fun usesArk(number: String): Boolean {
    val routes = LocalCallRoutes.current
    return remember(routes, number) { routes?.arkLinkFor(number) != null }
}

@Composable
internal fun PrimaryCallButton(number: String, onClick: () -> Unit) {
    val ark = usesArk(number)
    val haptics = rememberHaptics()
    val description = if (ark) stringResource(R.string.ark_call_description) else null
    Button(
        colors = ButtonDefaults.buttonColors(containerColor = CallGreen, contentColor = Color.White),
        modifier = if (description == null) Modifier else Modifier.semantics { contentDescription = description },
        onClick = {
            haptics.confirm()
            onClick()
        },
    ) {
        if (ark) Icon(painterResource(R.drawable.ic_ark_call), contentDescription = null)
        else Icon(Icons.Filled.Call, contentDescription = null)
        Text(
            stringResource(if (ark) R.string.incall_ark_call else R.string.dialpad_call),
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
internal fun CallRowIcon(number: String) {
    val card = MaterialTheme.colorScheme.surfaceContainerHigh
    if (usesArk(number)) {
        Icon(
            painterResource(R.drawable.ic_ark_call),
            contentDescription = stringResource(R.string.incall_ark_call),
            tint = remember(card) { arkCallIconTint(card) },
        )
    } else {
        Icon(
            Icons.Filled.Call,
            contentDescription = stringResource(R.string.dialpad_call),
            tint = remember(card) { callIconTint(card) },
        )
    }
}
