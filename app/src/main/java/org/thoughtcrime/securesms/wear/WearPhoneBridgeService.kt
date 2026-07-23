/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.wear

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.ChannelClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.tasks.await
import org.signal.core.models.database.StickerRecord
import org.signal.wearprotocol.WearAction
import org.signal.wearprotocol.WearAttachment
import org.signal.wearprotocol.WearChat
import org.signal.wearprotocol.WearConversation
import org.signal.wearprotocol.WearEnvelope
import org.signal.wearprotocol.WearMessage
import org.signal.wearprotocol.WearMessageKind
import org.signal.wearprotocol.WearProtocol
import org.signal.wearprotocol.WearReaction
import org.signal.wearprotocol.WearSticker
import org.thoughtcrime.securesms.conversation.v2.ConversationRepository
import org.thoughtcrime.securesms.chatlist.ChatListRepository
import org.thoughtcrime.securesms.components.settings.app.chats.folders.ChatFolderRecord
import org.thoughtcrime.securesms.components.settings.app.chats.folders.ChatFoldersRepository
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.StickerTables
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.jobs.AttachmentDownloadJob
import org.thoughtcrime.securesms.jobs.MultiDeviceDeleteSyncJob
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.Slide
import org.thoughtcrime.securesms.mms.SlideDeck
import org.thoughtcrime.securesms.mms.StickerSlide
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.ratelimit.RateLimitUtil
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.util.MessageConstraintsUtil
import org.thoughtcrime.securesms.stickers.StickerLocator
import com.google.android.gms.wearable.WearableListenerService
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Serves the paired watch from the phone's existing Signal account and encrypted message store. */
class WearPhoneBridgeService : WearableListenerService() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  override fun onMessageReceived(messageEvent: MessageEvent) {
    if (messageEvent.path != WearProtocol.REQUEST_PATH) return

    val request = runCatching { WearProtocol.decode(messageEvent.data) }.getOrElse {
      return
    }

    serviceScope.launch {
      val response = runCatching { handle(request) }
        .getOrElse { error ->
          request.copy(success = false, error = error.message ?: "Signal is unavailable on the phone")
        }

      runCatching {
        Wearable.getMessageClient(this@WearPhoneBridgeService)
          .sendMessage(messageEvent.sourceNodeId, WearProtocol.RESPONSE_PATH, WearProtocol.encode(response))
          .await()
      }
    }
  }

  override fun onChannelOpened(channel: ChannelClient.Channel) {
    if (!channel.path.startsWith(WearProtocol.ATTACHMENT_CHANNEL_PREFIX)) return
    val transferId = Uri.decode(channel.path.removePrefix(WearProtocol.ATTACHMENT_CHANNEL_PREFIX))
    serviceScope.launch {
      runCatching {
        val output = Wearable.getChannelClient(this@WearPhoneBridgeService).getOutputStream(channel).await()
        output.use { target ->
          val uri = runCatching { awaitAttachmentUri(transferId) }.getOrNull()
          val input = uri?.let { contentResolver.openInputStream(it) }
          if (input == null) {
            target.write(0)
            target.flush()
          } else {
            target.write(1)
            target.flush()
            input.use { it.copyTo(target, DEFAULT_BUFFER_SIZE) }
          }
        }
      }
      runCatching { Wearable.getChannelClient(this@WearPhoneBridgeService).close(channel).await() }
    }
  }

  private suspend fun handle(request: WearEnvelope): WearEnvelope {
    if (request.version != WearProtocol.CURRENT_VERSION) {
      return request.copy(success = false, error = "Update the Signal watch companion")
    }

    return when (request.action) {
      WearAction.GET_CHATS -> request.copy(success = true, chats = getChats())
      WearAction.GET_CONVERSATION -> {
        val threadId = request.threadId ?: return request.copy(success = false, error = "Missing chat")
        request.copy(success = true, conversation = getConversation(threadId, request.cursor))
      }
      WearAction.SEND_TEXT -> sendText(request)
      WearAction.SEND_STICKER -> sendSticker(request)
      WearAction.MARK_READ -> {
        val threadId = request.threadId ?: return request.copy(success = false, error = "Missing chat")
        ChatListRepository.markRead(setOf(threadId))
        request.copy(success = true)
      }
      WearAction.GET_STICKERS -> request.copy(success = true, stickers = getFavoriteStickers())
      WearAction.GET_ATTACHMENT -> getAttachment(request)
      WearAction.SEARCH_CHATS -> request.copy(success = true, chats = searchChats(request.text.orEmpty()))
      WearAction.SEND_REACTION -> sendReaction(request)
      WearAction.EDIT_MESSAGE -> editMessage(request)
      WearAction.DELETE_MESSAGE -> deleteMessage(request)
    }
  }

  private suspend fun getChats(): List<WearChat> {
    val allChats = ChatFoldersRepository.getCurrentFolders()
      .firstOrNull { it.folderType == ChatFolderRecord.FolderType.ALL }
      ?: ChatFolderRecord.getAllChatsFolderForBackup()

    return ChatListRepository.getAllThreads(allChats, ChatListRepository.UNFILTERED, isArchived = false)
      .take(WearProtocol.MAX_CHAT_COUNT)
      .map { row ->
        WearChat(
          threadId = row.threadId,
          title = row.title,
          preview = row.snippet.text.text,
          date = row.date,
          unreadCount = row.unreadCount,
          isMuted = row.isMuted,
          avatarColor = avatarColorFor(row.title)
        )
      }
  }

  private suspend fun searchChats(query: String): List<WearChat> {
    if (query.isBlank()) return getChats()
    val foldedQuery = query.trim().lowercase()
    return getChats().filter { it.title.lowercase().contains(foldedQuery) || it.preview.lowercase().contains(foldedQuery) }
  }

  private fun avatarColorFor(title: String): Int {
    val colors = intArrayOf(0xFF7357C8.toInt(), 0xFF318D78.toInt(), 0xFFB5694D.toInt(), 0xFF547BB9.toInt())
    return colors[(title.hashCode() and Int.MAX_VALUE) % colors.size]
  }

  private suspend fun getConversation(threadId: Long, cursor: Long?): WearConversation {
    val recipient = SignalDatabase.threads.getRecipientForThreadId(threadId)
      ?: throw IllegalArgumentException("That chat is no longer available")
    val offset = cursor?.coerceAtLeast(0) ?: 0L
    val records = MessageTable.mmsReaderFor(
      SignalDatabase.messages.getConversation(
        threadId = threadId,
        offset = offset,
        limit = WearProtocol.MAX_MESSAGES_PER_PAGE.toLong(),
        dateReceiveOrderBy = "DESC"
      )
    ).use { reader -> reader.toList() }.asReversed()

    return WearConversation(
      threadId = threadId,
      title = recipient.getDisplayName(applicationContext),
      messages = records.map { message ->
        val recordWithAttachments = MessageTable.withAttachmentData(message)
        val slides = (recordWithAttachments as? MmsMessageRecord)?.slideDeck?.slides.orEmpty()
        val attachments = slides.mapIndexed { index, slide -> slide.toWearAttachment(message.id, index) }
        val kind = messageKind(slides)
        WearMessage(
          messageId = message.id,
          body = if (message.isViewOnce) "View-once message" else message.body,
          timestamp = message.dateSent,
          fromSelf = message.isOutgoing,
          kind = kind,
          attachments = attachments.takeUnless { message.isViewOnce }.orEmpty(),
          isViewOnce = message.isViewOnce,
          expiresAt = message.expiresIn.takeIf { it > 0 }?.let { message.dateSent + it },
          reactions = SignalDatabase.reactions.getReactions(MessageId(message.id))
            .groupBy { it.emoji }
            .map { (emoji, records) -> WearReaction(emoji, records.size, records.any { it.author == Recipient.self().id }) },
          canEdit = !message.isViewOnce && message.isOutgoing && kind == WearMessageKind.TEXT && attachments.isEmpty() && MessageConstraintsUtil.isValidEditMessageSend(message, System.currentTimeMillis()),
          canDeleteForEveryone = MessageConstraintsUtil.isValidRemoteDeleteSend(message, System.currentTimeMillis())
        )
      },
      nextCursor = (offset + records.size).takeIf { records.size == WearProtocol.MAX_MESSAGES_PER_PAGE }
    )
  }

  private fun messageKind(slides: List<Slide>): WearMessageKind {
    return when {
      slides.any { it.hasSticker() } -> WearMessageKind.STICKER
      slides.any { it.hasImage() } -> WearMessageKind.IMAGE
      slides.any { it.hasVideo() } -> WearMessageKind.VIDEO
      slides.any { it.hasAudio() } -> WearMessageKind.AUDIO
      slides.any { it.hasDocument() } -> WearMessageKind.FILE
      else -> WearMessageKind.TEXT
    }
  }

  private fun Slide.toWearAttachment(messageId: Long, index: Int): WearAttachment {
    val attachment = asAttachment()
    return WearAttachment(
      transferId = "$messageId:$index",
      mimeType = contentType,
      fileName = fileName.orElse(null),
      sizeBytes = fileSize,
      width = attachment.width.takeIf { it > 0 },
      height = attachment.height.takeIf { it > 0 },
      isSticker = hasSticker()
    )
  }

  private fun sendText(request: WearEnvelope): WearEnvelope {
    val threadId = request.threadId ?: return request.copy(success = false, error = "Missing chat")
    val text = request.text?.trim().orEmpty()
    if (text.isEmpty()) return request.copy(success = false, error = "Write a message first")
    if (text.length > MAX_WATCH_MESSAGE_LENGTH) return request.copy(success = false, error = "Message is too long")

    val recipient = SignalDatabase.threads.getRecipientForThreadId(threadId)
      ?: return request.copy(success = false, error = "That chat is no longer available")
    val message = OutgoingMessage.quickReply(recipient, null, text, null)
    MessageSender.send(applicationContext, message, threadId, MessageSender.SendType.SIGNAL, null, null)
    return request.copy(success = true)
  }

  private fun sendSticker(request: WearEnvelope): WearEnvelope {
    val threadId = request.threadId ?: return request.copy(success = false, error = "Missing chat")
    val packId = request.stickerPackId ?: return request.copy(success = false, error = "Missing sticker pack")
    val packKey = request.stickerPackKey ?: return request.copy(success = false, error = "Missing sticker key")
    val stickerId = request.stickerId ?: return request.copy(success = false, error = "Missing sticker")
    val recipient = SignalDatabase.threads.getRecipientForThreadId(threadId)
      ?: return request.copy(success = false, error = "That chat is no longer available")
    val sticker = SignalDatabase.stickers.getSticker(packId, stickerId, isCover = false)
      ?: return request.copy(success = false, error = "That sticker is no longer available")
    if (sticker.packKey != packKey) return request.copy(success = false, error = "That sticker pack has changed")

    val locator = StickerLocator(sticker.packId, sticker.packKey, sticker.stickerId, sticker.emoji)
    val slide = StickerSlide(applicationContext, sticker.uri, sticker.size, locator, sticker.contentType)
    val deck = SlideDeck().apply { addSlide(slide) }
    val message = OutgoingMessage.quickReply(recipient, deck, "", null)
    MessageSender.send(applicationContext, message, threadId, MessageSender.SendType.SIGNAL, null, null)
    SignalDatabase.stickers.updateStickerLastUsedTime(sticker.rowId, System.currentTimeMillis())
    return request.copy(success = true)
  }

  private fun sendReaction(request: WearEnvelope): WearEnvelope {
    val messageId = request.targetMessageId ?: return request.copy(success = false, error = "Missing message")
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId)
      ?: return request.copy(success = false, error = "That message is no longer available")
    if (request.threadId != message.threadId) return request.copy(success = false, error = "That message is in another chat")

    val emoji = request.text?.takeIf { it.isNotBlank() }
      ?: return request.copy(success = false, error = "Missing reaction")
    val current = SignalDatabase.reactions.getReactions(MessageId(messageId))
      .firstOrNull { it.author == Recipient.self().id }

    if (current?.emoji == emoji) {
      MessageSender.sendReactionRemoval(applicationContext, MessageId(messageId), current)
    } else {
      MessageSender.sendNewReaction(applicationContext, MessageId(messageId), emoji)
    }
    return request.copy(success = true)
  }

  private fun editMessage(request: WearEnvelope): WearEnvelope {
    val threadId = request.threadId ?: return request.copy(success = false, error = "Missing chat")
    val messageId = request.targetMessageId ?: return request.copy(success = false, error = "Missing message")
    val text = request.text?.trim().orEmpty()
    if (text.isBlank()) return request.copy(success = false, error = "Write a message first")
    if (text.length > MAX_WATCH_MESSAGE_LENGTH) return request.copy(success = false, error = "Message is too long")

    val target = SignalDatabase.messages.getMessageRecordOrNull(messageId)
      ?: return request.copy(success = false, error = "That message is no longer available")
    if (target.threadId != threadId || !target.isOutgoing || !MessageConstraintsUtil.isValidEditMessageSend(target, System.currentTimeMillis())) {
      return request.copy(success = false, error = "This message can no longer be edited")
    }
    val recipient = SignalDatabase.threads.getRecipientForThreadId(threadId)
      ?: return request.copy(success = false, error = "That chat is no longer available")

    ConversationRepository(applicationContext, false).sendMessage(
      threadId = threadId,
      threadRecipient = recipient,
      metricId = null,
      body = text,
      slideDeck = null,
      scheduledDate = -1,
      messageToEdit = MessageId(messageId),
      quote = null,
      mentions = emptyList(),
      bodyRanges = null,
      contacts = emptyList(),
      linkPreviews = emptyList(),
      preUploadResults = emptyList(),
      isViewOnce = false
    ).blockingAwait()
    return request.copy(success = true)
  }

  private fun deleteMessage(request: WearEnvelope): WearEnvelope {
    val threadId = request.threadId ?: return request.copy(success = false, error = "Missing chat")
    val messageId = request.targetMessageId ?: return request.copy(success = false, error = "Missing message")
    val target = SignalDatabase.messages.getMessageRecordOrNull(messageId)
      ?: return request.copy(success = false, error = "That message is no longer available")
    if (target.threadId != threadId) return request.copy(success = false, error = "That message is in another chat")

    if (request.deleteForEveryone) {
      if (!MessageConstraintsUtil.isValidRemoteDeleteSend(target, System.currentTimeMillis())) {
        return request.copy(success = false, error = "This message can no longer be deleted for everyone")
      }
      MessageSender.sendRemoteDelete(messageId)
    } else {
      SignalDatabase.messages.deleteMessage(target.id)
      MultiDeviceDeleteSyncJob.enqueueMessageDeletes(setOf(target))
      if (target.isOutgoing && target.isPending) RateLimitUtil.unblockSendJobsForDeletedMessages()
    }
    return request.copy(success = true)
  }

  private fun getFavoriteStickers(): List<WearSticker> {
    return StickerTables.StickerRecordReader(SignalDatabase.stickers.getFavoriteStickers()).use { reader ->
      reader.take(40).map { sticker -> sticker.toWearSticker() }
    }
  }

  private fun StickerRecord.toWearSticker(): WearSticker = WearSticker(
    packId = packId,
    packKey = packKey,
    stickerId = stickerId,
    emoji = emoji,
    transferId = "sticker:$packId:$stickerId",
    contentType = contentType,
    sizeBytes = size
  )

  private suspend fun getAttachment(request: WearEnvelope): WearEnvelope {
    val transferId = request.text ?: return request.copy(success = false, error = "Missing attachment")
    val uri = runCatching { awaitAttachmentUri(transferId) }.getOrNull()
      ?: return request.copy(success = false, error = "Media is no longer available")
    val isSticker = transferId.startsWith("sticker:")
    val maxSide = if (isSticker) 256 else 512
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
      ?: return request.copy(success = false, error = "Media is no longer available")
    val sampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, maxSide)
    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
      ?: return request.copy(success = false, error = "This media format cannot be shown on the watch")
    val image = scaleBitmap(bitmap, maxSide)
    val output = ByteArrayOutputStream()
    image.compress(if (isSticker) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, if (isSticker) 100 else 74, output)
    bitmap.recycle()
    if (image !== bitmap) image.recycle()
    return request.copy(success = true, payloadBase64 = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
  }

  private fun calculateSampleSize(width: Int, height: Int, maxSide: Int): Int {
    var sampleSize = 1
    while (maxOf(width, height) / sampleSize > maxSide * 2) sampleSize *= 2
    return sampleSize
  }

  private fun findAttachmentUri(transferId: String): Uri? {
    if (transferId.startsWith("sticker:")) {
      val parts = transferId.split(':')
      if (parts.size != 3) return null
      val stickerId = parts[2].toIntOrNull() ?: return null
      val sticker = SignalDatabase.stickers.getSticker(parts[1], stickerId, isCover = false) ?: return null
      return sticker.uri
    }

    val parts = transferId.split(':')
    if (parts.size != 2) return null
    val messageId = parts[0].toLongOrNull() ?: return null
    val slideIndex = parts[1].toIntOrNull() ?: return null
    val message = runCatching { SignalDatabase.messages.getMessageRecord(messageId) }.getOrNull() ?: return null
    val slides = (MessageTable.withAttachmentData(message) as? MmsMessageRecord)?.slideDeck?.slides ?: return null
    val slide = slides.getOrNull(slideIndex) ?: return null
    return slide.uri ?: slide.thumbnailUri
  }

  private suspend fun awaitAttachmentUri(transferId: String): Uri? {
    if (transferId.startsWith("sticker:")) return findAttachmentUri(transferId)
    val parts = transferId.split(':')
    if (parts.size != 2) return null
    val messageId = parts[0].toLongOrNull() ?: return null
    val slideIndex = parts[1].toIntOrNull() ?: return null
    val message = runCatching { SignalDatabase.messages.getMessageRecord(messageId) }.getOrNull() ?: return null
    val slides = (MessageTable.withAttachmentData(message) as? MmsMessageRecord)?.slideDeck?.slides ?: return null
    val attachment = slides.getOrNull(slideIndex)?.asAttachment() as? DatabaseAttachment ?: return null
    if (attachment.transferState != AttachmentTable.TRANSFER_PROGRESS_DONE) {
      AttachmentDownloadJob.downloadAttachmentIfNeeded(attachment)
      return withTimeout(3 * 60 * 1000L) {
        while (true) {
          val refreshed = SignalDatabase.attachments.getAttachment(attachment.attachmentId) ?: return@withTimeout null
          when (refreshed.transferState) {
            AttachmentTable.TRANSFER_PROGRESS_DONE -> return@withTimeout refreshed.uri ?: refreshed.thumbnailUri
            AttachmentTable.TRANSFER_PROGRESS_FAILED,
            AttachmentTable.TRANSFER_PROGRESS_PERMANENT_FAILURE -> return@withTimeout null
            else -> delay(500)
          }
        }
        null
      }
    }
    return attachment.uri ?: attachment.thumbnailUri
  }

  private fun scaleBitmap(bitmap: Bitmap, maxSide: Int): Bitmap {
    val scale = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
    if (scale >= 1f) return bitmap
    return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
  }

  override fun onDestroy() {
    serviceScope.cancel()
    super.onDestroy()
  }

  private companion object {
    const val MAX_WATCH_MESSAGE_LENGTH = 10_000
  }
}
