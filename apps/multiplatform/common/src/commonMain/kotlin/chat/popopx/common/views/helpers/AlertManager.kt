package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.LocalBadge
import chat.popopx.common.platform.*
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.glass.popopxGlassRimOverlay
import chat.popopx.common.ui.glass.style
import chat.popopx.common.ui.theme.*
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

class AlertManager {
  // Don't use mutableStateOf() here, because it produces this if showing from POPOPXAPI.startChat():
  // java.lang.IllegalStateException: Reading a state that was created after the snapshot was taken or in a snapshot that has not yet been applied
  private var alertViews = MutableStateFlow(listOf<(@Composable () -> Unit)>())
  // A pinned alert is a modal confirmation that must survive unrelated stack pushes/pops and any
  // system dismiss request (outside tap / back); only its own buttons or hideAllAlerts() close it.
  private var pinnedAlert = MutableStateFlow<(@Composable () -> Unit)?>(null)

  fun showAlert(alert: @Composable () -> Unit) {
    Log.d(TAG, "AlertManager.showAlert")
    alertViews.value += alert
  }

  fun showPinnedAlert(alert: @Composable () -> Unit) {
    Log.d(TAG, "AlertManager.showPinnedAlert")
    pinnedAlert.value = alert
  }

  fun hidePinnedAlert() {
    pinnedAlert.value = null
  }

  fun hideAlert() {
    alertViews.value = ArrayList(alertViews.value).also { it.removeLastOrNull() }
  }

  fun hideAllAlerts() {
    alertViews.value = listOf()
    pinnedAlert.value = null
  }

  fun hasAlertsShown() = alertViews.value.isNotEmpty() || pinnedAlert.value != null

  fun showAlertDialogButtons(
    title: String,
    text: String? = null,
    buttons: @Composable () -> Unit,
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = this::hideAlert,
        title = alertTitle(title),
        buttons = {
          AlertContent(text, null, extraPadding = true) {
            buttons()
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertDialogButtonsColumn(
    title: String,
    text: String? = null,
    textAlign: TextAlign = TextAlign.Center,
    dismissible: Boolean = true,
    onDismissRequest: (() -> Unit)? = null,
    hostDevice: Pair<Long?, String>? = null,
    belowTextContent: @Composable (() -> Unit) = {},
    // When false, [text] is rendered as literal text — use for user-controlled content.
    parseHtml: Boolean = true,
    buttons: @Composable () -> Unit,
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = { onDismissRequest?.invoke(); if (dismissible) hideAlert() },
        title = alertTitle(title),
        buttons = {
          if (parseHtml) {
            AlertContent(text, hostDevice, extraPadding = true, textAlign = textAlign, belowTextContent = belowTextContent) {
              buttons()
            }
          } else {
            AlertContent(text?.let { AnnotatedString(it) }, hostDevice, extraPadding = true) {
              buttons()
            }
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertDialogButtonsColumn(
    title: String,
    text: AnnotatedString,
    onDismissRequest: (() -> Unit)? = null,
    hostDevice: Pair<Long?, String>? = null,
    buttons: @Composable () -> Unit,
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = { onDismissRequest?.invoke(); hideAlert() },
        title = alertTitle(title),
        buttons = {
          AlertContent(text, hostDevice, extraPadding = true) {
            buttons()
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertDialog(
    title: String,
    text: String? = null,
    confirmText: String = generalGetString(MR.strings.ok),
    onConfirm: (() -> Unit)? = null,
    dismissText: String = generalGetString(MR.strings.cancel_verb),
    onDismiss: (() -> Unit)? = null,
    onDismissRequest: (() -> Unit)? = null,
    destructive: Boolean = false,
    hostDevice: Pair<Long?, String>? = null,
    // When false, [text] is rendered as literal text — use for user-controlled content.
    parseHtml: Boolean = true,
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = { onDismissRequest?.invoke(); hideAlert() },
        title = alertTitle(title),
        buttons = {
          val buttonRow: @Composable () -> Unit = {
            Row(
              Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING),
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              val focusRequester = remember { FocusRequester() }
              LaunchedEffect(Unit) {
                // Wait before focusing to prevent auto-confirming if a user used Enter key on hardware keyboard
                delay(200)
                focusRequester.requestFocus()
              }
              TextButton(onClick = {
                onDismiss?.invoke()
                hideAlert()
              }) { Text(dismissText) }
              TextButton(onClick = {
                onConfirm?.invoke()
                hideAlert()
              }, Modifier.focusRequester(focusRequester)) { Text(confirmText, color = if (destructive) MaterialTheme.colors.error else Color.Unspecified) }
            }
          }
          if (parseHtml) {
            AlertContent(text, hostDevice, true, content = buttonRow)
          } else {
            AlertContent(text?.let { AnnotatedString(it) }, hostDevice, true, content = buttonRow)
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertDialogStacked(
    title: String,
    text: String? = null,
    confirmText: String = generalGetString(MR.strings.ok),
    onConfirm: (() -> Unit)? = null,
    dismissText: String = generalGetString(MR.strings.cancel_verb),
    onDismiss: (() -> Unit)? = null,
    onDismissRequest: (() -> Unit)? = null,
    destructive: Boolean = false
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = { onDismissRequest?.invoke(); hideAlert() },
        title = alertTitle(title),
        buttons = {
          AlertContent(text, null) {
            Column(
              Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING_HALF).padding(top = DEFAULT_PADDING, bottom = 2.dp),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
              TextButton(onClick = {
                onDismiss?.invoke()
                hideAlert()
              }) { Text(dismissText) }
              TextButton(onClick = {
                onConfirm?.invoke()
                hideAlert()
              }) { Text(confirmText, color = if (destructive) Color.Red else Color.Unspecified, textAlign = TextAlign.End) }
            }
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertMsg(
    title: String, text: String? = null,
    confirmText: String = generalGetString(MR.strings.ok),
    onConfirm: (() -> Unit)? = null,
    hostDevice: Pair<Long?, String>? = null,
    shareText: Boolean? = null
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = this::hideAlert,
        title = alertTitle(title),
        buttons = {
          AlertContent(text, hostDevice, extraPadding = true) {
            val focusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) {
              // Wait before focusing to prevent auto-confirming if a user used Enter key on hardware keyboard
              delay(200)
              focusRequester.requestFocus()
            }
            // Can pass shareText = false to prevent showing Share button if it's needed in a specific case
            val showShareButton = text != null && (shareText == true || (shareText == null && text.length > 500))
            Row(
              Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING),
              horizontalArrangement = if (showShareButton) Arrangement.SpaceBetween else Arrangement.Center
            ) {
              val clipboard = LocalClipboardManager.current
              if (showShareButton && text != null) {
                TextButton(onClick = {
                  clipboard.shareText(text)
                  hideAlert()
                }) { Text(stringResource(MR.strings.share_verb)) }
              }
              TextButton(
                onClick = {
                  onConfirm?.invoke()
                  hideAlert()
                },
                Modifier.focusRequester(focusRequester)
              ) {
                Text(confirmText, color = Color.Unspecified)
              }
            }
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertMsgWithProgress(
    title: String,
    text: String? = null,
  ) {
    showAlert {
      AlertDialog(
        onDismissRequest = this::hideAlert,
        title = alertTitle(title),
        buttons = {
          AlertContent(text, null) {
            Box(Modifier.fillMaxWidth().height(72.dp).padding(bottom = DEFAULT_PADDING * 2), contentAlignment = Alignment.Center) {
              CircularProgressIndicator(Modifier.size(36.dp).padding(4.dp), color = MaterialTheme.colors.secondary, strokeWidth = 3.dp)
            }
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  fun showAlertMsg(
    title: StringResource,
    text: StringResource? = null,
    confirmText: StringResource = MR.strings.ok,
    onConfirm: (() -> Unit)? = null,
    hostDevice: Pair<Long?, String>? = null,
  ) = showAlertMsg(generalGetString(title), if (text != null) generalGetString(text) else null, generalGetString(confirmText), onConfirm, hostDevice)

  fun showOpenChatAlert(
    profileName: String,
    profileFullName: String,
    profileImage: @Composable () -> Unit,
    profileBadge: LocalBadge? = null,
    nameCaption: String? = null,
    subtitle: String? = null,
    information: String? = null,
    secondaryInformation: Boolean = false,
    confirmText: String? = generalGetString(MR.strings.connect_plan_open_chat),
    onConfirm: (() -> Unit)? = null,
    connectOtherButton: String? = null,
    onConnectOther: (() -> Unit)? = null,
    dismissText: String = generalGetString(MR.strings.cancel_verb),
    onDismiss: (() -> Unit)? = null,
  ) {
    showPinnedAlert {
      AlertDialog(
        // The confirm dialog stays until one of its buttons is tapped: an outside touch, back press
        // or system cancel request is ignored instead of dismissing it and cancelling the flow.
        onDismissRequest = {},
        buttons = {
          AlertContent(text = null as String?, null) {
            Column(
              Modifier
                .padding(top = DEFAULT_PADDING_HALF)
                .width(360.dp),
              verticalArrangement = Arrangement.SpaceEvenly
            ) {
              Column(
                Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING),
                horizontalAlignment = Alignment.CenterHorizontally
              ) {
                profileImage()
                Spacer(Modifier.height(DEFAULT_PADDING_HALF))
                val nameFontSize = MaterialTheme.typography.h4.fontSize
                Text(
                  buildAnnotatedString {
                    append(profileName)
                    if (profileBadge != null) {
                      append(" ")
                      appendInlineContent(id = "nameBadge")
                    }
                  },
                  inlineContent =
                    if (profileBadge != null) mapOf("nameBadge" to nameBadgeInline(profileBadge, nameFontSize)) else emptyMap(),
                  textAlign = TextAlign.Center,
                  style = MaterialTheme.typography.h4,
                  lineHeight = 20.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 2,
                  modifier = Modifier.fillMaxWidth()
                )

                if (nameCaption != null) {
                  Spacer(Modifier.height(DEFAULT_PADDING_HALF))
                  Text(
                    nameCaption,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.body2,
                    color = MaterialTheme.colors.secondary,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth()
                  )
                }
                if (profileFullName.isNotEmpty() && profileFullName != profileName) {
                  Spacer(Modifier.height(DEFAULT_PADDING_HALF))
                  Text(
                    profileFullName,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.body2,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth()
                  )
                }
                if (subtitle != null) {
                  Spacer(Modifier.height(DEFAULT_PADDING_HALF))
                  Text(
                    subtitle,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.body2,
                    color = MaterialTheme.colors.secondary,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                  )
                }
                if (information != null) {
                  Spacer(Modifier.height(DEFAULT_PADDING_HALF))
                  Text(
                    information,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.body2,
                    color = if (secondaryInformation) MaterialTheme.colors.secondary else Color.Unspecified,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                  )
                }
              }

              Column(
                Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING_HALF).padding(top = DEFAULT_PADDING, bottom = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally
              ) {
                val focusRequester = remember { FocusRequester() }
                LaunchedEffect(Unit) {
                  // Wait before focusing to prevent auto-confirming if a user used Enter key on hardware keyboard
                  delay(200)
                  focusRequester.requestFocus()
                }
                if (confirmText != null && onConfirm != null) {
                  TextButton(onClick = {
                    onConfirm.invoke()
                    hidePinnedAlert()
                  }, Modifier.focusRequester(focusRequester)) {
                    Text(confirmText)
                  }
                }
                if (connectOtherButton != null && onConnectOther != null) {
                  TextButton(onClick = {
                    onConnectOther.invoke()
                    hidePinnedAlert()
                  }) {
                    Text(connectOtherButton)
                  }
                }
                TextButton(onClick = {
                  onDismiss?.invoke()
                  hidePinnedAlert()
                }, if (confirmText == null) Modifier.focusRequester(focusRequester) else Modifier) {
                  Text(dismissText)
                }
              }
            }
          }
        },
        modifier = popopxAlertModifier(),
        backgroundColor = popopxAlertBackground(),
        shape = RoundedCornerShape(corner = CornerSize(25.dp))
      )
    }
  }

  @Composable
  fun showInView() {
    val pinned = pinnedAlert.collectAsState().value
    val alerts = alertViews.collectAsState().value
    (pinned ?: alerts.lastOrNull())?.invoke()
  }

  companion object {
    val shared = AlertManager()
    val privacySensitive = AlertManager()
  }
}

private fun alertTitle(title: String): (@Composable () -> Unit)? {
  return {
    Text(
      title,
      Modifier.fillMaxWidth(),
      textAlign = TextAlign.Center,
      fontSize = 20.sp
    )
  }
}

/**
 * Glisse Elevated for alert dialogs: the near-opaque lift (86%) plus the lit top rim over the
 * 25dp shape. The dialog lives in its own window, so the material is a tone, not a backdrop blur;
 * the desktop tree keeps the surface colour its baselines recorded.
 */
@Composable
private fun popopxAlertBackground(): Color =
  if (appPlatform.isAndroid) PopopxGlassTier.Elevated.style().opaqueFill else MaterialTheme.colors.surface

@Composable
private fun popopxAlertModifier(): Modifier {
  if (!appPlatform.isAndroid) return Modifier
  val style = PopopxGlassTier.Elevated.style()
  return Modifier.popopxGlassRimOverlay(25.dp, style.rimShine, style.edge, style.topLitRim)
}

@Composable
private fun AlertContent(
  text: String?,
  hostDevice: Pair<Long?, String>?,
  extraPadding: Boolean = false,
  textAlign: TextAlign = TextAlign.Center,
  belowTextContent: @Composable (() -> Unit) = {},
  content: @Composable (() -> Unit)
) {
  BoxWithConstraints {
    Column(
      Modifier
        .padding(bottom = if (appPlatform.isDesktop) DEFAULT_PADDING else DEFAULT_PADDING_HALF)
    ) {
      if (appPlatform.isDesktop) {
        HostDeviceTitle(hostDevice, extraPadding = extraPadding)
      } else {
        Spacer(Modifier.size(DEFAULT_PADDING_HALF))
      }
      CompositionLocalProvider(LocalContentAlpha provides ContentAlpha.high) {
        if (text != null) {
          Column(Modifier.heightIn(max = this@BoxWithConstraints.maxHeight * 0.7f)
            .padding(start = DEFAULT_PADDING, end = DEFAULT_PADDING)
            .verticalScroll(rememberScrollState())
          ) {
            SelectionContainer {
              Text(
                escapedHtmlToAnnotatedString(text, LocalDensity.current),
                Modifier.fillMaxWidth(),
                fontSize = 16.sp,
                textAlign = textAlign,
                color = MaterialTheme.colors.secondary
              )
            }
            belowTextContent()
            Spacer(Modifier.height(DEFAULT_PADDING * 1.5f))
          }
        }
      }
      content()
    }
  }
}

@Composable
private fun AlertContent(text: AnnotatedString?, hostDevice: Pair<Long?, String>?, extraPadding: Boolean = false, content: @Composable (() -> Unit)) {
  BoxWithConstraints {
    Column(
      Modifier
        .verticalScroll(rememberScrollState())
        .padding(bottom = if (appPlatform.isDesktop) DEFAULT_PADDING else DEFAULT_PADDING_HALF)
    ) {
      if (appPlatform.isDesktop) {
        HostDeviceTitle(hostDevice, extraPadding = extraPadding)
      } else {
        Spacer(Modifier.size(DEFAULT_PADDING_HALF))
      }
      CompositionLocalProvider(LocalContentAlpha provides ContentAlpha.high) {
        if (text != null) {
          Column(
            Modifier.heightIn(max = this@BoxWithConstraints.maxHeight * 0.7f)
              .verticalScroll(rememberScrollState())
          ) {
            SelectionContainer {
              Text(
                text,
                Modifier.fillMaxWidth().padding(start = DEFAULT_PADDING, end = DEFAULT_PADDING, bottom = DEFAULT_PADDING * 1.5f),
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colors.secondary
              )
            }
          }
        }
      }
      content()
    }
  }
}

fun hostDevice(rhId: Long?): Pair<Long?, String>? = if (rhId == null && chatModel.remoteHosts.isNotEmpty()) {
  null to ChatModel.controller.appPrefs.deviceNameForRemoteAccess.get()!!
} else if (rhId == null) {
  null
} else {
  rhId to (chatModel.remoteHosts.firstOrNull { it.remoteHostId == rhId }?.hostDeviceName?.ifEmpty { rhId.toString() } ?: rhId.toString())
}

@Composable
private fun HostDeviceTitle(hostDevice: Pair<Long?, String>?, extraPadding: Boolean = false) {
  if (hostDevice != null) {
    Row(Modifier.fillMaxWidth().padding(top = 5.dp, bottom = if (extraPadding) DEFAULT_PADDING * 2 else DEFAULT_PADDING_HALF), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
      Icon(painterResource(if (hostDevice.first == null) MR.images.ic_desktop else MR.images.ic_smartphone_300), null, Modifier.size(15.dp), tint = MaterialTheme.colors.secondary)
      Spacer(Modifier.width(10.dp))
      Text(hostDevice.second, color = MaterialTheme.colors.secondary)
    }
  } else {
    Spacer(Modifier.height(if (extraPadding) DEFAULT_PADDING * 2 else 0.dp))
  }
}
