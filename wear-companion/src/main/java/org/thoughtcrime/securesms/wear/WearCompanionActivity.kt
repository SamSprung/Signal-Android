/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.widget.VideoView
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.gms.wearable.Wearable
import org.signal.wearprotocol.WearAction
import org.signal.wearprotocol.WearChat
import org.signal.wearprotocol.WearConversation
import org.signal.wearprotocol.WearEnvelope
import org.signal.wearprotocol.WearMessageKind
import org.signal.wearprotocol.WearProtocol
import org.signal.wearprotocol.WearReaction
import org.signal.wearprotocol.WearSticker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

private val SignalBlue = Color(0xFF3A76F0)
private val WatchBackground = Color(0xFF08090B)
private val IncomingBubble = Color(0xFF24272B)
private val MutedText = Color(0xFF9BA0A7)

class WearCompanionActivity : ComponentActivity() {
  private var isPhoneConnected by mutableStateOf(false)
  private var chats by mutableStateOf<List<WearChat>?>(null)
  private var currentConversation by mutableStateOf<WearConversation?>(null)
  private var stickers by mutableStateOf<List<WearSticker>?>(null)
  private var loadedMedia by mutableStateOf<Map<String, String>>(emptyMap())
  private var mediaFiles by mutableStateOf<Map<String, String>>(emptyMap())
  private val transferScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var activeThreadId: Long? = null
  private var receiverRegistered = false

  private val responseReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      val payload = intent.getByteArrayExtra(WearResponseListenerService.EXTRA_PAYLOAD) ?: return
      val response = runCatching { WearProtocol.decode(payload) }.getOrNull() ?: return
      if (response.version != WearProtocol.CURRENT_VERSION) return

      when (response.action) {
        WearAction.GET_CHATS -> chats = response.chats.orEmpty()
        WearAction.GET_CONVERSATION -> currentConversation = response.conversation
        WearAction.GET_STICKERS -> stickers = response.stickers.orEmpty()
        WearAction.GET_ATTACHMENT -> {
          val transferId = response.text
          val data = response.payloadBase64
          if (response.success == true && transferId != null && data != null) {
            loadedMedia = loadedMedia + (transferId to data)
          }
        }
        WearAction.SEND_TEXT,
        WearAction.SEND_STICKER,
        WearAction.SEND_REACTION,
        WearAction.EDIT_MESSAGE,
        WearAction.DELETE_MESSAGE -> {
          if (response.success == true) {
            activeThreadId?.let(::openConversation)
            request(WearAction.GET_CHATS)
          }
        }
        WearAction.SEARCH_CHATS -> chats = response.chats.orEmpty()
        WearAction.MARK_READ -> Unit
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent {
      WearCompanionApp(
        isPhoneConnected = isPhoneConnected,
        chats = chats,
        conversation = currentConversation,
        stickers = stickers,
        loadedMedia = loadedMedia,
        mediaFiles = mediaFiles,
        onRefresh = { request(WearAction.GET_CHATS) },
        onSearch = { query -> request(WearAction.SEARCH_CHATS, text = query) },
        onOpenConversation = ::openConversation,
        onSendText = { threadId, text -> request(WearAction.SEND_TEXT, threadId = threadId, text = text) },
        onRequestStickers = { request(WearAction.GET_STICKERS) },
        onSendSticker = { threadId, sticker ->
          request(
            action = WearAction.SEND_STICKER,
            threadId = threadId,
            stickerPackId = sticker.packId,
            stickerPackKey = sticker.packKey,
            stickerId = sticker.stickerId
          )
        },
        onRequestMedia = { transferId -> request(WearAction.GET_ATTACHMENT, text = transferId) },
        onStreamMedia = ::streamMedia,
        onReact = { threadId, messageId, emoji -> request(WearAction.SEND_REACTION, threadId = threadId, targetMessageId = messageId, text = emoji) },
        onEditMessage = { threadId, messageId, text -> request(WearAction.EDIT_MESSAGE, threadId = threadId, targetMessageId = messageId, text = text) },
        onDeleteMessage = { threadId, messageId, forEveryone -> request(WearAction.DELETE_MESSAGE, threadId = threadId, targetMessageId = messageId, deleteForEveryone = forEveryone) }
      )
    }
  }

  override fun onStart() {
    super.onStart()
    ContextCompat.registerReceiver(this, responseReceiver, IntentFilter(WearResponseListenerService.ACTION_RESPONSE), ContextCompat.RECEIVER_NOT_EXPORTED)
    receiverRegistered = true
    request(WearAction.GET_CHATS)
  }

  override fun onStop() {
    if (receiverRegistered) {
      unregisterReceiver(responseReceiver)
      receiverRegistered = false
    }
    super.onStop()
  }

  override fun onDestroy() {
    transferScope.cancel()
    mediaFiles.values.forEach { File(it).delete() }
    super.onDestroy()
  }

  private fun streamMedia(transferId: String, mimeType: String) {
    if (mediaFiles.containsKey(transferId)) return
    transferScope.launch {
      runCatching {
        val nodes = Wearable.getNodeClient(this@WearCompanionActivity).connectedNodes.await()
        val node = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull() ?: error("Phone is not connected")
        val channelClient = Wearable.getChannelClient(this@WearCompanionActivity)
        val channel = channelClient.openChannel(node.id, WearProtocol.ATTACHMENT_CHANNEL_PREFIX + Uri.encode(transferId)).await()
        val destination = File(cacheDir, "wear-media-${transferId.hashCode()}.${mediaExtension(mimeType)}")
        try {
          val input = channelClient.getInputStream(channel).await()
          input.use { source ->
            if (source.read() != 1) throw IOException("Phone could not load this attachment")
            destination.outputStream().use { source.copyTo(it) }
          }
        } finally {
          channelClient.close(channel).await()
        }
        destination
      }.onSuccess { file ->
        withContext(Dispatchers.Main) { mediaFiles = mediaFiles + (transferId to file.absolutePath) }
      }
    }
  }

  private fun mediaExtension(mimeType: String): String = when (mimeType.lowercase()) {
    "video/mp4" -> "mp4"
    "video/webm" -> "webm"
    "video/3gpp" -> "3gp"
    "audio/ogg" -> "ogg"
    "audio/mp4" -> "m4a"
    "audio/mpeg" -> "mp3"
    "audio/aac" -> "aac"
    "audio/amr" -> "amr"
    "audio/3gpp" -> "3gp"
    else -> "media"
  }

  private fun openConversation(threadId: Long) {
    activeThreadId = threadId
    currentConversation = null
    request(WearAction.GET_CONVERSATION, threadId = threadId)
    request(WearAction.MARK_READ, threadId = threadId)
  }

  private fun request(
    action: WearAction,
    threadId: Long? = null,
    text: String? = null,
    stickerPackId: String? = null,
    stickerPackKey: String? = null,
    stickerId: Int? = null,
    targetMessageId: Long? = null,
    deleteForEveryone: Boolean = false
  ) {
    val envelope = WearEnvelope(
      requestId = UUID.randomUUID().toString(),
      action = action,
      threadId = threadId,
      text = text,
      stickerPackId = stickerPackId,
      stickerPackKey = stickerPackKey,
      stickerId = stickerId,
      targetMessageId = targetMessageId,
      deleteForEveryone = deleteForEveryone
    )

    Wearable.getNodeClient(this).connectedNodes
      .addOnSuccessListener { nodes ->
        val node = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull()
        if (node == null) {
          isPhoneConnected = false
          return@addOnSuccessListener
        }
        isPhoneConnected = true
        Wearable.getMessageClient(this)
          .sendMessage(node.id, WearProtocol.REQUEST_PATH, WearProtocol.encode(envelope))
          .addOnFailureListener { isPhoneConnected = false }
      }
      .addOnFailureListener { isPhoneConnected = false }
  }
}

private enum class WatchMessageKind { TEXT, STICKER, IMAGE, VIDEO, AUDIO, FILE, OTHER }

private data class WatchMessage(
  val id: Long,
  val text: String,
  val fromMe: Boolean,
  val kind: WatchMessageKind = WatchMessageKind.TEXT,
  val transferId: String? = null,
  val mediaLabel: String? = null,
  val mimeType: String? = null,
  val isViewOnce: Boolean = false,
  val reactions: List<WearReaction> = emptyList(),
  val canEdit: Boolean = false,
  val canDeleteForEveryone: Boolean = false
)

private data class WatchConversation(
  val id: Long,
  val name: String,
  val initials: String,
  val color: Color,
  val unread: Int,
  val messages: List<WatchMessage>
) {
  val preview: String
    get() = messages.lastOrNull()?.let {
      when (it.kind) {
        WatchMessageKind.TEXT -> it.text
        WatchMessageKind.STICKER -> "Sent a sticker"
          WatchMessageKind.IMAGE -> "Sent a photo"
          WatchMessageKind.VIDEO -> "Sent a video"
          WatchMessageKind.AUDIO -> "Sent audio"
          WatchMessageKind.FILE -> "Sent a file"
          WatchMessageKind.OTHER -> "Sent an attachment"
      }
    } ?: "No messages yet"
}

@Composable
private fun WearCompanionApp(
  isPhoneConnected: Boolean,
  chats: List<WearChat>?,
  conversation: WearConversation?,
  stickers: List<WearSticker>?,
  loadedMedia: Map<String, String>,
  mediaFiles: Map<String, String>,
  onRefresh: () -> Unit,
  onSearch: (String) -> Unit,
  onOpenConversation: (Long) -> Unit,
  onSendText: (Long, String) -> Unit,
  onRequestStickers: () -> Unit,
  onSendSticker: (Long, WearSticker) -> Unit,
  onRequestMedia: (String) -> Unit,
  onStreamMedia: (String, String) -> Unit,
  onReact: (Long, Long, String) -> Unit,
  onEditMessage: (Long, Long, String) -> Unit,
  onDeleteMessage: (Long, Long, Boolean) -> Unit
) {
  val conversations = chats.orEmpty().map { chat ->
    val messages = conversation?.takeIf { it.threadId == chat.threadId }?.messages.orEmpty().map { message ->
      val attachment = message.attachments.firstOrNull()
      WatchMessage(
        id = message.messageId,
        text = message.body,
        fromMe = message.fromSelf,
        kind = when (message.kind) {
          WearMessageKind.STICKER -> WatchMessageKind.STICKER
          WearMessageKind.IMAGE -> WatchMessageKind.IMAGE
          WearMessageKind.VIDEO -> WatchMessageKind.VIDEO
          WearMessageKind.AUDIO,
          WearMessageKind.VOICE -> WatchMessageKind.AUDIO
          WearMessageKind.FILE -> WatchMessageKind.FILE
          else -> WatchMessageKind.TEXT
        },
        transferId = attachment?.transferId,
        mediaLabel = attachment?.fileName,
        mimeType = attachment?.mimeType,
        isViewOnce = message.isViewOnce,
        reactions = message.reactions,
        canEdit = message.canEdit,
        canDeleteForEveryone = message.canDeleteForEveryone
      )
    }
    WatchConversation(
      id = chat.threadId,
      name = chat.title,
      initials = chat.title.split(' ').take(2).mapNotNull { it.firstOrNull()?.toString() }.joinToString(""),
      color = Color(chat.avatarColor),
      unread = chat.unreadCount,
      messages = messages
    )
  }
  var selectedId by remember { mutableStateOf<Long?>(null) }
  val selected = conversations.firstOrNull { it.id == selectedId }

  BackHandler(enabled = selected != null) { selectedId = null }

  MaterialTheme {
    Surface(modifier = Modifier.fillMaxSize(), color = WatchBackground) {
      if (!isPhoneConnected) {
        PhoneConnectionPage(onRetry = onRefresh)
      } else if (selected == null) {
        ChatListPage(
          conversations = conversations,
          isLoading = chats == null,
          onSearch = onSearch,
          onSelect = {
            selectedId = it
            onOpenConversation(it)
          },
          onRefresh = onRefresh
        )
      } else {
        ConversationPage(
          conversation = selected,
          onBack = { selectedId = null },
          stickers = stickers,
          loadedMedia = loadedMedia,
          mediaFiles = mediaFiles,
          onRequestStickers = onRequestStickers,
          onRequestMedia = onRequestMedia,
          onStreamMedia = onStreamMedia,
          onSend = { text -> onSendText(selected.id, text) },
          onReact = { messageId, emoji -> onReact(selected.id, messageId, emoji) },
          onEditMessage = { messageId, text -> onEditMessage(selected.id, messageId, text) },
          onDeleteMessage = { messageId, forEveryone -> onDeleteMessage(selected.id, messageId, forEveryone) },
          onSendSticker = { sticker ->
            onSendSticker(selected.id, sticker)
          }
        )
      }
    }
  }
}

@Composable
private fun ChatListPage(
  conversations: List<WatchConversation>,
  isLoading: Boolean,
  onSearch: (String) -> Unit,
  onSelect: (Long) -> Unit,
  onRefresh: () -> Unit
) {
  var query by remember { mutableStateOf("") }
  Column(modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(SignalBlue))
          Text("Signal", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        Text("PHONE CONNECTED", color = MutedText, fontSize = 9.sp, letterSpacing = 1.sp)
      }
      IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
        Icon(Icons.Filled.Refresh, contentDescription = "Refresh chats", tint = MutedText, modifier = Modifier.size(18.dp))
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(IncomingBubble).padding(start = 12.dp, end = 4.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      BasicTextField(
        value = query,
        onValueChange = { query = it },
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 12.sp),
        decorationBox = { inner ->
          Box {
            if (query.isEmpty()) Text("Search chats", color = MutedText, fontSize = 12.sp)
            inner()
          }
        },
        modifier = Modifier.weight(1f).padding(vertical = 10.dp)
      )
      IconButton(onClick = { onSearch(query.trim()) }, modifier = Modifier.size(34.dp)) {
        Icon(Icons.Filled.Search, contentDescription = "Search chats", tint = SignalBlue, modifier = Modifier.size(18.dp))
      }
    }

    if (isLoading) {
      Text("Loading chats…", color = MutedText, fontSize = 12.sp, modifier = Modifier.padding(top = 20.dp).align(Alignment.CenterHorizontally))
    } else if (conversations.isEmpty()) {
      Text("No chats to show", color = MutedText, fontSize = 12.sp, modifier = Modifier.padding(top = 20.dp).align(Alignment.CenterHorizontally))
    } else {
      LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(conversations, key = { it.id }) { conversation ->
          ChatRow(conversation = conversation, onClick = { onSelect(conversation.id) })
        }
      }
    }
  }
}

@Composable
private fun PhoneConnectionPage(onRetry: () -> Unit) {
  Column(
    modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Box(modifier = Modifier.size(42.dp).clip(CircleShape).background(SignalBlue), contentAlignment = Alignment.Center) {
      Text("S", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
    }
    Spacer(Modifier.height(12.dp))
    Text("Connect to Signal", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(6.dp))
    Text("Keep the paired phone nearby with Signal installed.", color = MutedText, fontSize = 11.sp)
    Spacer(Modifier.height(12.dp))
    IconButton(onClick = onRetry, modifier = Modifier.size(38.dp).clip(CircleShape).background(IncomingBubble)) {
      Icon(Icons.Filled.Refresh, contentDescription = "Try connecting again", tint = SignalBlue)
    }
  }
}

@Composable
private fun ChatRow(conversation: WatchConversation, onClick: () -> Unit) {
  Row(
    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Avatar(conversation)
    Column(modifier = Modifier.weight(1f)) {
      Text(conversation.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(conversation.preview, color = MutedText, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (conversation.unread > 0) {
      Box(modifier = Modifier.size(19.dp).clip(CircleShape).background(SignalBlue), contentAlignment = Alignment.Center) {
        Text(conversation.unread.toString(), color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
      }
    }
  }
}

@Composable
private fun Avatar(conversation: WatchConversation) {
  Box(modifier = Modifier.size(34.dp).clip(CircleShape).background(conversation.color), contentAlignment = Alignment.Center) {
    Text(conversation.initials, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
  }
}

@Composable
private fun ConversationPage(
  conversation: WatchConversation,
  onBack: () -> Unit,
  stickers: List<WearSticker>?,
  loadedMedia: Map<String, String>,
  mediaFiles: Map<String, String>,
  onRequestStickers: () -> Unit,
  onRequestMedia: (String) -> Unit,
  onStreamMedia: (String, String) -> Unit,
  onSend: (String) -> Unit,
  onSendSticker: (WearSticker) -> Unit,
  onReact: (Long, String) -> Unit,
  onEditMessage: (Long, String) -> Unit,
  onDeleteMessage: (Long, Boolean) -> Unit
) {
  var draft by remember(conversation.id) { mutableStateOf("") }
  var showStickers by remember(conversation.id) { mutableStateOf(false) }
  var actionMessage by remember(conversation.id) { mutableStateOf<WatchMessage?>(null) }
  var editingMessageId by remember(conversation.id) { mutableStateOf<Long?>(null) }
  var showDeleteConfirmation by remember(conversation.id) { mutableStateOf(false) }
  var deleteForEveryone by remember(conversation.id) { mutableStateOf(false) }

  Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to chats", tint = Color.White)
      }
      Spacer(Modifier.size(4.dp))
      Avatar(conversation)
      Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
        Text(conversation.name, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("Signal", color = MutedText, fontSize = 10.sp)
      }
    }

    LazyColumn(
      modifier = Modifier.weight(1f).fillMaxWidth(),
      reverseLayout = false,
      verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
      items(conversation.messages) { message ->
        MessageBubble(
          message = message,
          encodedMedia = message.transferId?.let(loadedMedia::get),
          mediaFile = message.transferId?.let(mediaFiles::get),
          onRequestMedia = onRequestMedia,
          onStreamMedia = onStreamMedia,
          onOpenActions = { actionMessage = message },
          onReact = { emoji -> onReact(message.id, emoji) }
        )
      }
    }

    if (showStickers) {
      StickerTray(
        onSelect = { sticker ->
          onSendSticker(sticker)
          showStickers = false
        },
        stickers = stickers
      )
    }

    if (editingMessageId != null) {
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Editing message", color = MutedText, fontSize = 10.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { editingMessageId = null; draft = "" }) { Text("Cancel") }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      IconButton(
        onClick = {
          showStickers = !showStickers
          if (showStickers) onRequestStickers()
        },
        modifier = Modifier.size(36.dp)
      ) {
        Icon(Icons.Filled.EmojiEmotions, contentDescription = "Choose a sticker", tint = SignalBlue)
      }
      BasicTextField(
        value = draft,
        onValueChange = { draft = it },
        modifier = Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(IncomingBubble).padding(horizontal = 12.dp, vertical = 9.dp),
        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 12.sp),
        singleLine = true,
        decorationBox = { inner ->
          Box {
            if (draft.isEmpty()) Text("Reply…", color = MutedText, fontSize = 12.sp)
            inner()
          }
        }
      )
      IconButton(
        onClick = {
          val message = draft.trim()
          if (message.isNotEmpty()) {
            val editId = editingMessageId
            if (editId != null) onEditMessage(editId, message) else onSend(message)
            draft = ""
            editingMessageId = null
          }
        },
        enabled = draft.isNotBlank(),
        modifier = Modifier.size(36.dp)
      ) {
        Icon(Icons.Filled.Send, contentDescription = "Send reply", tint = if (draft.isNotBlank()) SignalBlue else MutedText)
      }
    }
  }

  val selectedMessage = actionMessage
  if (selectedMessage != null && !showDeleteConfirmation) {
    AlertDialog(
      onDismissRequest = { actionMessage = null },
      title = { Text("Message actions") },
      text = {
        Column {
          Text("React", fontSize = 12.sp, color = MutedText)
          Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
            listOf("👍", "❤️", "😂", "😮", "😢", "🙏").forEach { emoji ->
              TextButton(onClick = { onReact(selectedMessage.id, emoji); actionMessage = null }) { Text(emoji) }
            }
          }
          if (selectedMessage.canEdit) {
            TextButton(onClick = {
              editingMessageId = selectedMessage.id
              draft = selectedMessage.text
              actionMessage = null
            }) { Text("Edit message") }
          }
          TextButton(onClick = { deleteForEveryone = false; showDeleteConfirmation = true }) { Text("Delete for me") }
          if (selectedMessage.canDeleteForEveryone) {
            TextButton(onClick = { deleteForEveryone = true; showDeleteConfirmation = true }) { Text("Delete for everyone") }
          }
        }
      },
      confirmButton = {},
      dismissButton = { TextButton(onClick = { actionMessage = null }) { Text("Close") } }
    )
  }

  if (selectedMessage != null && showDeleteConfirmation) {
    AlertDialog(
      onDismissRequest = { showDeleteConfirmation = false },
      title = { Text(if (deleteForEveryone) "Delete for everyone?" else "Delete for me?") },
      text = { Text(if (deleteForEveryone) "This removes the message for everyone in the conversation." else "This removes the message from this device and your linked devices.") },
      confirmButton = {
        TextButton(onClick = {
          onDeleteMessage(selectedMessage.id, deleteForEveryone)
          showDeleteConfirmation = false
          actionMessage = null
        }) { Text("Delete") }
      },
      dismissButton = { TextButton(onClick = { showDeleteConfirmation = false }) { Text("Cancel") } }
    )
  }
}

@Composable
private fun MessageBubble(
  message: WatchMessage,
  encodedMedia: String?,
  mediaFile: String?,
  onRequestMedia: (String) -> Unit,
  onStreamMedia: (String, String) -> Unit,
  onOpenActions: () -> Unit,
  onReact: (String) -> Unit
) {
  val bitmap = remember(encodedMedia) {
    encodedMedia?.let { encoded ->
      runCatching { BitmapFactory.decodeByteArray(Base64.decode(encoded, Base64.DEFAULT), 0, Base64.decode(encoded, Base64.DEFAULT).size) }.getOrNull()
    }
  }
  Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = if (message.fromMe) Arrangement.End else Arrangement.Start) {
    Box(
      modifier = Modifier
        .fillMaxWidth(0.86f)
        .clip(RoundedCornerShape(16.dp))
        .background(if (message.fromMe) SignalBlue else IncomingBubble)
        .combinedClickable(onClick = onOpenActions, onLongClick = onOpenActions)
        .padding(horizontal = 11.dp, vertical = 8.dp)
    ) {
      Column {
      when (message.kind) {
        WatchMessageKind.IMAGE -> {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(Color(0xFF48545D))
              .clickable(enabled = !message.isViewOnce && message.transferId != null) { message.transferId?.let(onRequestMedia) },
            verticalArrangement = Arrangement.Bottom
          ) {
            if (message.isViewOnce) {
              Text("View once photo", color = Color.White, fontSize = 11.sp, modifier = Modifier.padding(12.dp))
            } else if (bitmap != null) {
              Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = message.mediaLabel ?: "Photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().height(116.dp)
              )
            } else {
              Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Image, contentDescription = null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(24.dp))
                Text(message.mediaLabel ?: "Tap to view photo", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
              }
            }
          }
        }
        WatchMessageKind.STICKER -> {
          if (bitmap != null) {
            Image(bitmap = bitmap.asImageBitmap(), contentDescription = "Sticker", contentScale = ContentScale.Fit, modifier = Modifier.size(96.dp))
          } else {
            Text(text = message.text.ifBlank { "Tap to view sticker" }, color = Color.White, fontSize = 30.sp, lineHeight = 36.sp, modifier = Modifier.clickable(enabled = message.transferId != null) { message.transferId?.let(onRequestMedia) })
          }
        }
        WatchMessageKind.TEXT -> Text(text = if (message.isViewOnce) "View-once message" else message.text, color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        WatchMessageKind.VIDEO -> {
          if (mediaFile != null && !message.isViewOnce) {
            WatchVideoPlayer(mediaFile)
          } else {
            Text(
              text = if (message.isViewOnce) "View-once video" else "▶  Tap to download video",
              color = Color.White,
              fontSize = 12.sp,
              modifier = Modifier.clickable(enabled = !message.isViewOnce && message.transferId != null && message.mimeType != null) {
                if (message.transferId != null && message.mimeType != null) onStreamMedia(message.transferId, message.mimeType)
              }.padding(vertical = 8.dp)
            )
          }
        }
        WatchMessageKind.AUDIO -> {
          if (mediaFile != null && !message.isViewOnce) {
            WatchAudioPlayer(mediaFile)
          } else {
            Text(
              text = if (message.isViewOnce) "View-once audio" else "▶  Tap to download audio",
              color = Color.White,
              fontSize = 12.sp,
              modifier = Modifier.clickable(enabled = !message.isViewOnce && message.transferId != null && message.mimeType != null) {
                if (message.transferId != null && message.mimeType != null) onStreamMedia(message.transferId, message.mimeType)
              }.padding(vertical = 8.dp)
            )
          }
        }
        WatchMessageKind.FILE -> Text(message.mediaLabel ?: "File · tap to load", color = Color.White, fontSize = 12.sp, modifier = Modifier.clickable(enabled = message.transferId != null) { message.transferId?.let(onRequestMedia) })
        WatchMessageKind.OTHER -> Text(message.mediaLabel ?: "Attachment", color = Color.White, fontSize = 12.sp)
      }
        if (message.reactions.isNotEmpty()) {
          Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 5.dp)) {
            message.reactions.forEach { reaction ->
              Text(
                text = "${reaction.emoji} ${reaction.count}",
                color = Color.White,
                fontSize = 10.sp,
                modifier = Modifier.clip(RoundedCornerShape(12.dp))
                  .background(if (reaction.fromSelf) SignalBlue.copy(alpha = 0.75f) else WatchBackground.copy(alpha = 0.7f))
                  .clickable { onReact(reaction.emoji) }
                  .padding(horizontal = 6.dp, vertical = 3.dp)
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun WatchVideoPlayer(path: String) {
  val context = LocalContext.current
  var isPlaying by remember(path) { mutableStateOf(false) }
  val videoView = remember(path) {
    VideoView(context).apply {
      setOnPreparedListener { start(); isPlaying = true }
      setOnCompletionListener { isPlaying = false }
      setVideoPath(path)
    }
  }
  DisposableEffect(videoView) { onDispose { videoView.stopPlayback() } }
  Column {
    AndroidView(factory = { videoView }, modifier = Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(10.dp)))
    TextButton(onClick = { if (videoView.isPlaying) { videoView.pause(); isPlaying = false } else { videoView.start(); isPlaying = true } }) {
      Icon(if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, contentDescription = null)
      Text(if (isPlaying) "Pause video" else "Play video")
    }
  }
}

@Composable
private fun WatchAudioPlayer(path: String) {
  var player by remember(path) { mutableStateOf<MediaPlayer?>(null) }
  var isPrepared by remember(path) { mutableStateOf(false) }
  var isPlaying by remember(path) { mutableStateOf(false) }

  DisposableEffect(path) {
    val mediaPlayer = MediaPlayer()
    player = mediaPlayer
    mediaPlayer.setAudioAttributes(
      AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    )
    mediaPlayer.setOnPreparedListener { isPrepared = true }
    mediaPlayer.setOnCompletionListener { isPlaying = false; it.seekTo(0) }
    runCatching { mediaPlayer.setDataSource(path); mediaPlayer.prepareAsync() }
    onDispose { mediaPlayer.release(); player = null }
  }

  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    IconButton(
      onClick = {
        val activePlayer = player ?: return@IconButton
        if (isPlaying) { activePlayer.pause(); isPlaying = false } else if (isPrepared) { activePlayer.start(); isPlaying = true }
      },
      enabled = isPrepared,
      modifier = Modifier.size(36.dp).clip(CircleShape).background(SignalBlue)
    ) {
      Icon(if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, contentDescription = if (isPlaying) "Pause audio" else "Play audio", tint = Color.White)
    }
    Text(if (isPrepared) "Voice message" else "Loading audio…", color = Color.White, fontSize = 12.sp)
  }
}

@Composable
private fun StickerTray(stickers: List<WearSticker>?, onSelect: (WearSticker) -> Unit) {
  Column(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(IncomingBubble).padding(8.dp)) {
    Text("Favorite stickers", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
    val choices = stickers.orEmpty()
    if (choices.isEmpty()) {
      Text("No favorites yet", color = MutedText, fontSize = 11.sp, modifier = Modifier.padding(8.dp))
    } else {
      choices.chunked(4).forEach { row ->
        Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
          row.forEach { sticker -> StickerButton(sticker, onSelect) }
        }
      }
    }
  }
}

@Composable
private fun StickerButton(sticker: WearSticker, onSelect: (WearSticker) -> Unit) {
  Text(
    text = sticker.emoji,
    fontSize = 25.sp,
    modifier = Modifier.clip(CircleShape).clickable { onSelect(sticker) }.padding(5.dp)
  )
}
