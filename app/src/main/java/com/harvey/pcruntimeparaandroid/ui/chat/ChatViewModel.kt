package com.harvey.pcruntimeparaandroid.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.harvey.pcruntimeparaandroid.PCLauncherApplication
import com.harvey.pcruntimeparaandroid.data.chat.AnonymousIdManager
import com.harvey.pcruntimeparaandroid.data.chat.ChatMessage
import com.harvey.pcruntimeparaandroid.data.chat.ChatRepository
import com.harvey.pcruntimeparaandroid.data.chat.MessageStatus
import com.harvey.pcruntimeparaandroid.data.chat.PresenceManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ChatViewModel(
    private val repository: ChatRepository,
    anonymousIdManager: AnonymousIdManager,
    private val presenceManager: PresenceManager,
) : ViewModel() {

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _typingUsers = MutableStateFlow<List<String>>(emptyList())
    val typingUsers: StateFlow<List<String>> = _typingUsers.asStateFlow()

    private val _onlineUsers = MutableStateFlow<Set<String>>(emptySet())
    val onlineUsers: StateFlow<Set<String>> = _onlineUsers.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    val currentUserId: String = anonymousIdManager.getAnonymousId()
    private val anonymousName: String = anonymousIdManager.getAnonymousName()

    private var observationJob: Job? = null
    private var lastTypingSent = false

    fun startObserving() {
        if (observationJob?.isActive == true) return
        _errorMessage.value = null
        if (_messages.value.isEmpty()) {
            _isLoading.value = true
        }
        presenceManager.goOnline()

        observationJob = viewModelScope.launch {
            launch {
                repository.getMessages().collect { result ->
                    _isLoading.value = false
                    result.onSuccess { list ->
                        _errorMessage.value = null
                        _messages.value = list
                        list.filter { it.userId != currentUserId && it.status != MessageStatus.READ }
                            .forEach { message ->
                                repository.markMessageAsRead(message.id)
                            }
                    }.onFailure { err ->
                        _errorMessage.value = err.localizedMessage ?: "No se pudo conectar al chat"
                    }
                }
            }
            launch {
                repository.getTypingUsers(currentUserId).collect { users ->
                    _typingUsers.value = users
                }
            }
            launch {
                presenceManager.observeOnlineUsers().collect { users ->
                    _onlineUsers.value = users
                }
            }
        }
    }

    fun stopObserving() {
        observationJob?.cancel()
        observationJob = null
        onTyping(false)
        presenceManager.goOffline()
    }

    fun retry() {
        stopObserving()
        startObserving()
    }

    fun onTyping(isTyping: Boolean) {
        if (isTyping == lastTypingSent) return
        lastTypingSent = isTyping
        repository.setTypingStatus(currentUserId, anonymousName, isTyping)
    }

    fun sendMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val newMessage = ChatMessage(
            id = "",
            userId = currentUserId,
            senderName = anonymousName,
            text = trimmed,
            timestamp = System.currentTimeMillis(),
            status = MessageStatus.SENT,
        )
        repository.sendMessage(newMessage)
        onTyping(false)
    }

    override fun onCleared() {
        super.onCleared()
        stopObserving()
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as PCLauncherApplication
                ChatViewModel(
                    repository = app.container.chatRepository,
                    anonymousIdManager = app.container.anonymousIdManager,
                    presenceManager = app.container.presenceManager,
                )
            }
        }
    }
}
