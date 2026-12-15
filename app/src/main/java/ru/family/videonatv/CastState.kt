package ru.family.videonatv

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class TvStatus { SEARCHING, FOUND, NOT_FOUND }
enum class PlaybackStatus { IDLE, PREPARING, PLAYING, PAUSED, STOPPED }

data class CastUiState(
    val tvStatus: TvStatus = TvStatus.SEARCHING,
    val tvName: String = "",
    val tvIp: String = "",
    val link: String = "",
    val busy: Boolean = false,
    val playback: PlaybackStatus = PlaybackStatus.IDLE,
    val title: String = "",
    val position: String = "",
    val duration: String = "",
    val error: String = "",
    val info: String = "",
    val serviceRunning: Boolean = false,
    val volume: Int? = null,
    val muted: Boolean = false,
    val remoteBusy: Boolean = false,
    val reconnecting: Boolean = false
)

object CastState {
    private val _state = MutableStateFlow(CastUiState())
    val state: StateFlow<CastUiState> = _state

    fun update(transform: (CastUiState) -> CastUiState) {
        _state.value = transform(_state.value)
    }
}

class UserException(message: String) : Exception(message)
