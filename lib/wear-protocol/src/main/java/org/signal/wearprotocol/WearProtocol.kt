/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.wearprotocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Versioned request and response payloads exchanged between Signal Android and its Wear OS companion. */
@Serializable
data class WearEnvelope(
  val version: Int = WearProtocol.CURRENT_VERSION,
  val requestId: String,
  val action: WearAction,
  val threadId: Long? = null,
  val text: String? = null,
  val stickerPackId: String? = null,
  val stickerPackKey: String? = null,
  val stickerId: Int? = null,
  val targetMessageId: Long? = null,
  val deleteForEveryone: Boolean = false,
  val payloadBase64: String? = null,
  val cursor: Long? = null,
  val success: Boolean? = null,
  val error: String? = null,
  val chats: List<WearChat>? = null,
  val conversation: WearConversation? = null,
  val stickers: List<WearSticker>? = null
)

@Serializable
enum class WearAction {
  GET_CHATS,
  GET_CONVERSATION,
  SEND_TEXT,
  SEND_STICKER,
  MARK_READ,
  SEARCH_CHATS,
  GET_STICKERS,
  SEND_REACTION,
  GET_ATTACHMENT,
  EDIT_MESSAGE,
  DELETE_MESSAGE
}

@Serializable
data class WearChat(
  val threadId: Long,
  val title: String,
  val preview: String,
  val date: Long,
  val unreadCount: Int,
  val isMuted: Boolean,
  val avatarColor: Int
)

@Serializable
data class WearConversation(
  val threadId: Long,
  val title: String,
  val messages: List<WearMessage>,
  val nextCursor: Long? = null
)

@Serializable
data class WearMessage(
  val messageId: Long,
  val body: String,
  val timestamp: Long,
  val fromSelf: Boolean,
  val kind: WearMessageKind = WearMessageKind.TEXT,
  val attachments: List<WearAttachment> = emptyList(),
  val reactions: List<WearReaction> = emptyList(),
  val isViewOnce: Boolean = false,
  val expiresAt: Long? = null,
  val canEdit: Boolean = false,
  val canDeleteForEveryone: Boolean = false
)

@Serializable
enum class WearMessageKind {
  TEXT,
  IMAGE,
  VIDEO,
  AUDIO,
  VOICE,
  STICKER,
  FILE,
  CONTACT,
  POLL,
  CALL,
  SYSTEM
}

@Serializable
data class WearAttachment(
  val transferId: String,
  val mimeType: String,
  val fileName: String? = null,
  val sizeBytes: Long,
  val width: Int? = null,
  val height: Int? = null,
  val durationMs: Long? = null,
  val isSticker: Boolean = false
)

@Serializable
data class WearReaction(
  val emoji: String,
  val count: Int,
  val fromSelf: Boolean
)

@Serializable
data class WearSticker(
  val packId: String,
  val packKey: String,
  val stickerId: Int,
  val emoji: String,
  val transferId: String,
  val contentType: String,
  val sizeBytes: Long
)

object WearProtocol {
  const val CURRENT_VERSION = 1
  const val REQUEST_PATH = "/signal/wear/request"
  const val RESPONSE_PATH = "/signal/wear/response"
  const val ATTACHMENT_PATH = "/signal/wear/attachment"
  const val ATTACHMENT_CHANNEL_PREFIX = "/signal/wear/attachment/"
  const val MAX_CHAT_COUNT = 30
  const val MAX_MESSAGES_PER_PAGE = 40

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun encode(envelope: WearEnvelope): ByteArray = json.encodeToString(envelope).encodeToByteArray()

  fun decode(payload: ByteArray): WearEnvelope = json.decodeFromString(payload.decodeToString())
}
