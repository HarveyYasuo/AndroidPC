package com.harvey.pcruntimeparaandroid.data.chat

/**
 * Estado de entrega/lectura compatible con el esquema de Realtime Database
 * usado por GamesPC.
 */
enum class MessageStatus {
    SENT,
    DELIVERED,
    READ,
}

/**
 * Mensaje del chat general compartido. Los nombres de campos y valores por
 * defecto deben coincidir exactamente con el nodo `chat` de Firebase.
 */
data class ChatMessage(
    val id: String = "",
    val userId: String = "",
    val senderName: String = "",
    val text: String = "",
    val timestamp: Long = 0L,
    val status: MessageStatus = MessageStatus.SENT,
)
