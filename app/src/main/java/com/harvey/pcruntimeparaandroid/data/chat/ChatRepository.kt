package com.harvey.pcruntimeparaandroid.data.chat

import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Repositorio para el chat general sobre Firebase Realtime Database.
 * Usa exactamente los nodos `chat` y `typing` compartidos con GamesPC.
 */
class ChatRepository(databaseReference: DatabaseReference) {

    private val chatRef = databaseReference.child("chat")
    private val typingRef = databaseReference.child("typing")

    fun getMessages(): Flow<Result<List<ChatMessage>>> = callbackFlow {
        val query = chatRef.orderByKey().limitToLast(MAX_MESSAGES)
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = buildList {
                    for (child in snapshot.children) {
                        val parsed = runCatching { child.getValue(ChatMessage::class.java) }.getOrNull()
                        if (parsed != null) {
                            add(parsed.copy(id = child.key.orEmpty()))
                        }
                    }
                }.sortedBy { it.timestamp }
                trySend(Result.success(list))
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(Result.failure(error.toException()))
            }
        }
        query.addValueEventListener(listener)
        awaitClose { query.removeEventListener(listener) }
    }

    fun markMessageAsRead(messageId: String) {
        if (messageId.isNotEmpty()) {
            chatRef.child(messageId).child("status").setValue(MessageStatus.READ)
        }
    }

    fun setTypingStatus(userId: String, userName: String, isTyping: Boolean) {
        if (isTyping) {
            typingRef.child(userId).setValue(userName)
        } else {
            typingRef.child(userId).removeValue()
        }
    }

    fun getTypingUsers(currentUserId: String): Flow<List<String>> = callbackFlow {
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val typingUsers = buildList {
                    for (child in snapshot.children) {
                        val userId = child.key
                        val userName = child.getValue(String::class.java)
                        if (userId != currentUserId && !userName.isNullOrBlank()) {
                            add(userName)
                        }
                    }
                }
                trySend(typingUsers)
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(emptyList())
            }
        }
        typingRef.addValueEventListener(listener)
        awaitClose { typingRef.removeEventListener(listener) }
    }

    fun sendMessage(message: ChatMessage) {
        chatRef.push().setValue(message)
    }

    companion object {
        private const val MAX_MESSAGES = 200
    }
}
