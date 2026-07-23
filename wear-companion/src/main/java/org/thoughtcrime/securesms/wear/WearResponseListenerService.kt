/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.wear

import android.content.Intent
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import org.signal.wearprotocol.WearProtocol

/** Delivers phone responses to the foreground watch UI without storing message plaintext on disk. */
class WearResponseListenerService : WearableListenerService() {
  override fun onMessageReceived(messageEvent: MessageEvent) {
    if (messageEvent.path != WearProtocol.RESPONSE_PATH) return

    sendBroadcast(
      Intent(ACTION_RESPONSE)
        .setPackage(packageName)
        .putExtra(EXTRA_PAYLOAD, messageEvent.data)
    )
  }

  companion object {
    const val ACTION_RESPONSE = "org.thoughtcrime.securesms.wear.RESPONSE"
    const val EXTRA_PAYLOAD = "payload"
  }
}
