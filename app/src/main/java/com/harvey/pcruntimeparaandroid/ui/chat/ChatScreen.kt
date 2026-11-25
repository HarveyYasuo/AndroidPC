package com.harvey.pcruntimeparaandroid.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.harvey.pcruntimeparaandroid.data.chat.ChatMessage
import com.harvey.pcruntimeparaandroid.data.chat.MessageStatus
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val OnlineGreenColor = Color(0xFF4ADE80)
private val ReadCheckColor = Color(0xFF4ADE80)

@Composable
fun ChatScreen(
    onBack: () -> Unit,
    chatViewModel: ChatViewModel = viewModel(factory = ChatViewModel.Factory),
) {
    var messageText by remember { mutableStateOf("") }
    var showEmojiPicker by remember { mutableStateOf(false) }
    val messages by chatViewModel.messages.collectAsState()
    val typingUsers by chatViewModel.typingUsers.collectAsState()
    val onlineUsers by chatViewModel.onlineUsers.collectAsState()
    val isLoading by chatViewModel.isLoading.collectAsState()
    val errorMessage by chatViewModel.errorMessage.collectAsState()
    val currentUserId = chatViewModel.currentUserId
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, chatViewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> chatViewModel.startObserving()
                Lifecycle.Event.ON_STOP -> chatViewModel.stopObserving()
                else -> Unit
            }
        }
        chatViewModel.startObserving()
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            chatViewModel.stopObserving()
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    LaunchedEffect(messageText) {
        chatViewModel.onTyping(messageText.isNotBlank())
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ChatSubHeader(
            onlineCount = onlineUsers.size,
            onBack = onBack,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when {
                isLoading && messages.isEmpty() -> {
                    CircularProgressIndicator(
                        color = TgColors.Accent,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
                errorMessage != null && messages.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp)
                            .liquidGlass(shape = RoundedCornerShape(22.dp), fillAlpha = 0.52f)
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = errorMessage ?: "Error al cargar el chat",
                            color = TgColors.Secondary,
                            fontSize = 15.sp,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = chatViewModel::retry) {
                            Text("Reintentar", color = TgColors.Accent, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                messages.isEmpty() -> {
                    Text(
                        text = "Sin mensajes todavía.\nSé el primero en saludar.",
                        color = TgColors.Secondary,
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    )
                }
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        contentPadding = PaddingValues(vertical = 10.dp),
                    ) {
                        itemsIndexed(messages, key = { index, m -> m.id.ifEmpty { "idx-$index-${m.timestamp}" } }) { index, message ->
                            val prevMessage = if (index > 0) messages[index - 1] else null
                            val nextMessage = if (index < messages.size - 1) messages[index + 1] else null

                            val showDateHeader = shouldShowDateHeader(prevMessage, message)
                            if (showDateHeader) DateHeader(timestamp = message.timestamp)

                            val isSameUserAsPrev = prevMessage?.userId == message.userId && !showDateHeader
                            val isSameUserAsNext = nextMessage?.userId == message.userId &&
                                !shouldShowDateHeader(message, nextMessage)

                            MessageItem(
                                message = message,
                                currentUserId = currentUserId,
                                isOnline = onlineUsers.contains(message.userId),
                                showName = !isSameUserAsPrev,
                                isFirstInGroup = !isSameUserAsPrev,
                                isLastInGroup = !isSameUserAsNext,
                            )

                            if (!isSameUserAsNext) Spacer(modifier = Modifier.height(6.dp))
                        }
                    }
                }
            }
        }

        AnimatedVisibility(visible = typingUsers.isNotEmpty()) {
            val typingText = when {
                typingUsers.size == 1 -> "${typingUsers[0]} está escribiendo..."
                typingUsers.size == 2 -> "${typingUsers[0]} y ${typingUsers[1]} están escribiendo..."
                else -> "${typingUsers[0]} y ${typingUsers.size - 1} más están escribiendo..."
            }
            Text(
                text = typingText,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                fontSize = 12.sp,
                color = TgColors.Accent,
                fontWeight = FontWeight.Medium,
            )
        }

        AnimatedVisibility(visible = showEmojiPicker) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .height(196.dp)
                    .liquidGlass(shape = RoundedCornerShape(22.dp), fillAlpha = 0.64f),
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(8),
                    contentPadding = PaddingValues(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(quickEmojis) { emoji ->
                        Text(
                            text = emoji,
                            fontSize = 22.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { messageText += emoji }
                                .padding(4.dp),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .liquidGlass(shape = RoundedCornerShape(26.dp), fillAlpha = 0.64f)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { showEmojiPicker = !showEmojiPicker },
                modifier = Modifier.size(38.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.EmojiEmotions,
                    contentDescription = "Emojis",
                    tint = if (showEmojiPicker) TgColors.Accent else TgColors.Secondary,
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = messageText,
                    onValueChange = { messageText = it },
                    maxLines = 4,
                    cursorBrush = SolidColor(TgColors.Accent),
                    textStyle = LocalTextStyle.current.copy(
                        color = Color.White,
                        fontSize = 15.sp,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        if (messageText.isEmpty()) {
                            Text(
                                text = "Escribe un mensaje...",
                                color = TgColors.Secondary,
                                fontSize = 15.sp,
                            )
                        }
                        inner()
                    },
                )
            }

            Spacer(modifier = Modifier.width(6.dp))

            val canSend = messageText.isNotBlank()
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .liquidGlass(
                        shape = CircleShape,
                        selected = canSend,
                        fillAlpha = if (canSend) 0.34f else 0.25f,
                    )
                    .clickable(enabled = canSend) {
                        chatViewModel.sendMessage(messageText)
                        messageText = ""
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = "Enviar",
                    tint = if (canSend) Color.White else TgColors.Secondary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

@Composable
private fun ChatSubHeader(
    onlineCount: Int,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .liquidGlass(shape = RoundedCornerShape(18.dp), fillAlpha = 0.50f)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(38.dp)) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Volver",
                tint = Color.White,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Chat general",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onlineCount > 0) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(OnlineGreenColor),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "$onlineCount en línea",
                        color = TgColors.Secondary,
                        fontSize = 12.sp,
                    )
                } else {
                    Text(
                        text = "Sala compartida AndroidPC · GamesPC",
                        color = TgColors.Secondary,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun DateHeader(timestamp: Long) {
    val dateText = getFormattedDate(timestamp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .liquidGlass(shape = RoundedCornerShape(50), fillAlpha = 0.46f)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Text(
                text = dateText,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = TgColors.Secondary,
            )
        }
    }
}

@Composable
private fun MessageItem(
    message: ChatMessage,
    currentUserId: String,
    isOnline: Boolean,
    showName: Boolean,
    isFirstInGroup: Boolean,
    isLastInGroup: Boolean,
) {
    val isCurrentUser = message.userId == currentUserId
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val shape = RoundedCornerShape(
        topStart = if (!isCurrentUser && !isFirstInGroup) 6.dp else 18.dp,
        topEnd = if (isCurrentUser && !isFirstInGroup) 6.dp else 18.dp,
        bottomStart = if (!isCurrentUser && !isLastInGroup) 6.dp else 18.dp,
        bottomEnd = if (isCurrentUser && !isLastInGroup) 6.dp else 18.dp,
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isCurrentUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 285.dp)
                .animateContentSize(tween(250))
                .liquidGlass(
                    shape = shape,
                    selected = isCurrentUser,
                    fillAlpha = if (isCurrentUser) 0.28f else 0.48f,
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (showName) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = message.senderName.ifBlank { "Anónimo" },
                        color = if (isCurrentUser) Color.White.copy(alpha = 0.82f) else TgColors.Accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (isOnline && !isCurrentUser) {
                        Spacer(modifier = Modifier.width(5.dp))
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(OnlineGreenColor),
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
            }

            Text(
                text = message.text,
                color = Color.White,
                fontSize = 15.sp,
            )

            Spacer(Modifier.height(2.dp))
            Row(
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(
                    text = timeFormat.format(Date(message.timestamp)),
                    fontSize = 10.sp,
                    color = Color.White.copy(alpha = 0.68f),
                )
                if (isCurrentUser) {
                    Spacer(modifier = Modifier.width(4.dp))
                    AnimatedContent(targetState = message.status, label = "status") { status ->
                        MessageStatusIndicator(status)
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageStatusIndicator(status: MessageStatus) {
    val color = if (status == MessageStatus.READ) ReadCheckColor else Color.White.copy(alpha = 0.68f)
    val icon = if (status == MessageStatus.READ || status == MessageStatus.DELIVERED) {
        Icons.Rounded.DoneAll
    } else {
        Icons.Rounded.Done
    }
    Icon(
        imageVector = icon,
        contentDescription = status.name,
        modifier = Modifier.size(14.dp),
        tint = color,
    )
}

private fun shouldShowDateHeader(prev: ChatMessage?, current: ChatMessage): Boolean {
    if (prev == null) return true
    val cal1 = Calendar.getInstance().apply { timeInMillis = prev.timestamp }
    val cal2 = Calendar.getInstance().apply { timeInMillis = current.timestamp }
    return cal1.get(Calendar.DAY_OF_YEAR) != cal2.get(Calendar.DAY_OF_YEAR) ||
        cal1.get(Calendar.YEAR) != cal2.get(Calendar.YEAR)
}

private fun getFormattedDate(timestamp: Long): String {
    val now = Calendar.getInstance()
    val msgDate = Calendar.getInstance().apply { timeInMillis = timestamp }
    return when {
        isSameDay(now, msgDate) -> "Hoy"
        isYesterday(msgDate) -> "Ayer"
        else -> SimpleDateFormat("d 'de' MMMM", Locale.forLanguageTag("es-ES")).format(Date(timestamp))
    }
}

private fun isSameDay(cal1: Calendar, cal2: Calendar): Boolean =
    cal1.get(Calendar.DAY_OF_YEAR) == cal2.get(Calendar.DAY_OF_YEAR) &&
        cal1.get(Calendar.YEAR) == cal2.get(Calendar.YEAR)

private fun isYesterday(msgDate: Calendar): Boolean {
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    return isSameDay(yesterday, msgDate)
}

private val quickEmojis = listOf(
    "😀", "😁", "😂", "🤣", "😊", "😍", "😘", "😎",
    "🤩", "🥳", "😅", "😉", "🙃", "😴", "🤔", "😢",
    "😭", "😡", "🥺", "😱", "🤯", "😇", "🤗", "🤫",
    "👍", "👎", "👏", "🙌", "🤝", "💪", "🙏", "👋",
    "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "💖",
    "🔥", "✨", "⭐", "🎉", "🎮", "🕹️", "💾", "📱",
    "🖥️", "💻", "⚽", "🏀", "🎯", "🚀", "⚡", "💯",
    "😜", "🤙", "🫡", "🙈", "🍕", "☕", "🎵", "🆒",
)
