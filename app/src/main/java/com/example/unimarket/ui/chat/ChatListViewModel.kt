package com.example.unimarket.ui.chat

import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.unimarket.data.model.Conversation
import com.example.unimarket.data.repository.MessageRepository
import com.example.unimarket.data.repository.SessionRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import com.example.unimarket.ui.util.ErrorMessages
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn

data class ChatListUiState(
    val conversations: List<Conversation> = emptyList(),
    val currentUserId: Long? = null,
    val isLoading: Boolean = true,
    val errorMessage: String? = null
)

@HiltViewModel
class ChatListViewModel @Inject constructor(
    private val messageRepository: MessageRepository,
    sessionRepository: SessionRepository
) : ViewModel() {

    fun markVisibleAsRead(userId: Long, throughTimestamp: Long) {
        messageRepository.markMessagesAsRead(userId, throughTimestamp)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<ChatListUiState> = sessionRepository.currentUserId.flatMapLatest { userId ->
        if (userId == null) flowOf(ChatListUiState(isLoading = false))
        else messageRepository.getConversations(userId).map { conversations ->
            ChatListUiState(conversations = conversations, currentUserId = userId, isLoading = false)
        }
    }.catch { e ->
        ErrorMessages.log(e)
        emit(ChatListUiState(isLoading = false, errorMessage = ErrorMessages.LOAD_FAILED))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatListUiState())
}
